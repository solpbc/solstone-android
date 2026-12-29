// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.journalLocaleHeaderValue
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.IdentityState
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.ImportUploadProgressEvent

import app.solstone.platform.calendar.CalendarRuntimes
import app.solstone.platform.calendar.CalendarUiState
import app.solstone.observer.formfactor.phone.PhoneJournalPlace
import app.solstone.observer.formfactor.phone.PhoneCalendarBinding
import app.solstone.observer.formfactor.phone.PhoneCalendarPaneState
import app.solstone.observer.formfactor.phone.PhoneCalendarRow
import app.solstone.observer.formfactor.phone.LocalPhoneWatchSource
import app.solstone.observer.formfactor.phone.WatchSourcePageModel
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.formfactor.phone.LocalPhoneCalendar
import app.solstone.observer.formfactor.phone.LocalPhoneObsidian
import app.solstone.observer.formfactor.phone.LocalPhoneScreenshots
import app.solstone.observer.formfactor.phone.LocalPhoneFolders
import app.solstone.observer.formfactor.phone.PendingPhotoLocationAction
import app.solstone.observer.formfactor.phone.PhoneFoldersBinding
import app.solstone.observer.formfactor.phone.PhoneFoldersPickerNotice
import app.solstone.observer.formfactor.phone.PhoneFoldersState
import app.solstone.observer.formfactor.phone.PhotoLocationAccessState
import app.solstone.observer.formfactor.phone.resolvePhotoLocationAccessState
import app.solstone.observer.formfactor.phone.resolvePhotoLocationCopyTier
import app.solstone.observer.formfactor.phone.PhoneObsidianBinding
import app.solstone.observer.formfactor.phone.PhoneObsidianState
import app.solstone.observer.formfactor.phone.PhoneScreenshotsBinding
import app.solstone.observer.formfactor.phone.PhoneScreenshotsState
import app.solstone.platform.folders.FolderPickerNotice
import app.solstone.platform.folders.FoldersRuntimes
import app.solstone.platform.folders.FoldersUi
import app.solstone.platform.folders.androidMediaLocationRequestPermissions
import app.solstone.platform.folders.hasAndroidMediaLocationAccess
import app.solstone.platform.obsidian.ObsidianRuntimes
import app.solstone.platform.screenshots.ScreenshotUi
import app.solstone.platform.screenshots.ScreenshotsRuntimes
import app.solstone.observer.formfactor.phone.HeldFailedSegmentUi
import app.solstone.observer.formfactor.phone.LocalPhoneDistanceSystem
import app.solstone.observer.formfactor.phone.LocalPhoneHeldSegments
import app.solstone.observer.formfactor.phone.LocalJournalConfirmed
import androidx.compose.runtime.CompositionLocalProvider
import app.solstone.observer.formfactor.phone.LocalPhoneIntake
import app.solstone.observer.formfactor.phone.LocalPhoneSourceOrder
import app.solstone.observer.formfactor.phone.LocalPhoneStatusNow
import app.solstone.observer.formfactor.phone.LocalPhoneSwitchesRecovery
import app.solstone.observer.formfactor.phone.PhoneHeldSegmentsBinding
import app.solstone.observer.formfactor.phone.PhoneIntakeReading
import app.solstone.observer.formfactor.phone.PhoneIntakeSnapshot
import app.solstone.observer.formfactor.phone.PhoneStatusNow
import app.solstone.observer.formfactor.phone.PhoneSwitchesRecoveryBinding
import app.solstone.observer.formfactor.phone.switchesUnreadableSupportState
import app.solstone.observer.formfactor.phone.distanceSystem
import app.solstone.observer.formfactor.phone.measurementSystemNameBeforeApi28

import app.solstone.core.pl.JournalVersionReading
import app.solstone.observer.formfactor.phone.journalVersionDisplayText
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.work.acquireKeyed
import app.solstone.platform.work.authorizedPairing
import androidx.compose.runtime.collectAsState
import app.solstone.observer.formfactor.phone.LocalPhoneSharedSources
import app.solstone.observer.formfactor.phone.LocalPhoneSourcesCatalog
import app.solstone.observer.formfactor.phone.LocalPhoneGlow
import app.solstone.observer.formfactor.phone.LocalPhoneTiles
import app.solstone.observer.formfactor.phone.PhoneTilesBinding
import app.solstone.observer.formfactor.phone.tileOriginLine
import app.solstone.observer.formfactor.phone.PhoneOpenTile
import app.solstone.observer.formfactor.phone.PhoneTilesUiState
import app.solstone.observer.formfactor.phone.PhoneCatalogStatus
import app.solstone.observer.formfactor.phone.PhoneCatalogUiState
import app.solstone.observer.formfactor.phone.PhoneSharedSourceInfo
import app.solstone.observer.formfactor.phone.PhoneSourcesCatalogBinding
import app.solstone.observer.formfactor.phone.PhoneJournalShellActions
import app.solstone.observer.formfactor.phone.PhoneJournalShellState
import app.solstone.observer.formfactor.phone.PhoneNavigationInputs
import app.solstone.observer.formfactor.phone.PhoneObserverDeckState
import app.solstone.observer.formfactor.phone.PhoneObserverSourceActions
import app.solstone.observer.formfactor.phone.PhoneScreenVisibility
import app.solstone.observer.formfactor.phone.PhoneSettingsShellActions
import app.solstone.observer.formfactor.phone.PhoneSettingsShellState
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.PhoneStatusOverlay
import app.solstone.observer.formfactor.phone.applyStatusOverlay
import app.solstone.observer.formfactor.phone.isStatusOnline
import app.solstone.observer.formfactor.phone.shouldPollImports
import app.solstone.observer.formfactor.phone.shouldPollIntake
import app.solstone.observer.formfactor.phone.shouldPollWatch
import app.solstone.observer.formfactor.phone.mergedStagedReviews
import app.solstone.core.pl.validInAppJournalOpenPath
import app.solstone.core.pl.visitedInAppJournalPathFromUrl
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Rect
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.os.Build
import app.solstone.core.pl.WebTileLink
import app.solstone.core.pl.WebTileRecordPath
import app.solstone.platform.tilehost.SolstoneTileHost
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.net.Uri
import android.media.projection.MediaProjectionManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import app.solstone.observer.formfactor.phone.ScreenToggleAction
import app.solstone.observer.formfactor.phone.LocalPhoneImport
import app.solstone.observer.formfactor.phone.PhoneImportActions
import app.solstone.observer.formfactor.phone.PhoneImportBinding
import app.solstone.observer.formfactor.phone.screenToggleRoute
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.observer.phone.wear.PhoneWatchContactStore
import app.solstone.observer.phone.garmin.GarminWatchPage
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneObserverScreen
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.PhoneRouteStack
import app.solstone.observer.formfactor.phone.PhoneStatusSnapshot
import app.solstone.observer.formfactor.phone.PhoneStatusHost
import app.solstone.observer.formfactor.phone.PhoneStatusViewModel
import app.solstone.observer.formfactor.phone.SourcesViewModel
import app.solstone.observer.formfactor.phone.decodePhoneRoute
import app.solstone.observer.formfactor.phone.pairingBackEvent
import app.solstone.observer.formfactor.phone.phoneDefaultDetailStatusOf
import app.solstone.observer.formfactor.phone.resolvePhoneCaptureWidthDp
import app.solstone.observer.formfactor.phone.resolvePhoneStatusCapture
import app.solstone.observer.formfactor.phone.supportReportUrl
import app.solstone.observer.formfactor.phone.supportReportFields
import app.solstone.observer.formfactor.phone.supportState
import app.solstone.observer.formfactor.phone.readAndroidAboutFacts
import app.solstone.observer.formfactor.phone.rememberPhoneAboutBlock
import app.solstone.observer.harness.AsyncLoad
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.MigrationSurface
import app.solstone.observer.harness.migrationCopy
import app.solstone.observer.harness.ObserverStartMode
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReader
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.awaitingMarkConfirmation
import app.solstone.core.identity.confirmedFor
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.StoreInspectResult
import app.solstone.observer.formfactor.phone.MarkConfirmationRoute
import app.solstone.observer.formfactor.phone.manualMarkConfirmationRoute
import app.solstone.core.diagnostics.DiagnosticLogRead
import app.solstone.platform.work.DialDiagnostics
import app.solstone.platform.work.forgetPushAfterCleared
import app.solstone.platform.work.journalPushControls
import app.solstone.platform.work.pushPairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingProvenance
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.observer.formfactor.phone.PhoneTheme
import app.solstone.observer.formfactor.phone.CHECK_CONNECTION_RUNNING
import app.solstone.observer.formfactor.phone.checkConnectionResult
import app.solstone.observer.formfactor.phone.heldWhileCovered
import app.solstone.platform.work.revokeThisDeviceOnJournal
import app.solstone.observer.harness.HarnessPlStatus
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.platform.fgs.shouldAskForNotifications
import app.solstone.platform.fgs.ObserverNotification
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import app.solstone.observer.formfactor.phone.PhonePairingEvent
import app.solstone.observer.formfactor.phone.PhonePairingSession
import app.solstone.observer.formfactor.phone.routePhonePairIntent
import app.solstone.observer.scaffold.CameraAsk
import app.solstone.observer.scaffold.ObserverAppContainer
import app.solstone.observer.scaffold.ObserverApplication
import app.solstone.observer.scaffold.ObserverHarnessRuntime
import app.solstone.platform.work.JournalBrowserUpstreamAdapter
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.KeyedJournal
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.core.pl.journalMarkFromJid
import app.solstone.observer.formfactor.phone.CHECK_CONNECTION_REACHED
import app.solstone.observer.formfactor.phone.CHECK_CONNECTION_UNREACHED
import app.solstone.platform.work.SyncStores
import app.solstone.platform.work.SegmentDestination
import app.solstone.platform.work.retireFailedSegment
import app.solstone.platform.work.segmentDestination
import app.solstone.platform.work.syncStores
import app.solstone.core.pl.PairingMigrationListing
import app.solstone.core.pl.PairingMigrationOwner
import app.solstone.core.pl.PairingMigrationPendingReason
import app.solstone.core.pl.InitialClientDecision
import app.solstone.core.pl.PairingMigrationRecord
import app.solstone.core.pl.PairingMigrationResult
import app.solstone.core.pl.PairingMigrationStage
import app.solstone.core.pl.canOpenDeviceChoice
import app.solstone.core.pl.MigrationClient
import app.solstone.core.pl.TARGET_UNAVAILABLE_REASON
import androidx.compose.ui.platform.LocalConfiguration
import app.solstone.core.push.JournalNotificationRow
import app.solstone.core.push.NOTICE_STATE_NOT_READY
import app.solstone.core.push.NOTICE_STATE_OFFLINE
import app.solstone.core.push.NoticeProbe
import app.solstone.core.push.NoticeTestNote
import app.solstone.core.push.PairedNoticeTestPlan
import app.solstone.core.push.appNotificationsAllowed as noticeAppNotificationsAllowed
import app.solstone.core.push.journalChannelMuted
import app.solstone.core.push.noticeDeviceIsTablet
import app.solstone.core.push.noticeTestNoteAfterPairedSwitch
import app.solstone.core.push.noticeTestNoteAfterPost
import app.solstone.core.push.pairedNoticeTestPlan
import app.solstone.core.push.NoticePending
import app.solstone.core.push.NoticeReadGate
import app.solstone.core.push.NoticeSelection
import app.solstone.core.push.NoticeTurn
import app.solstone.core.push.applyNoticeProbe
import app.solstone.core.push.isNoticeLaunchAction
import app.solstone.core.push.journalNotificationRow
import app.solstone.core.push.journalOpenPath
import app.solstone.core.push.noticeCovered
import app.solstone.core.push.noticeItemPath
import app.solstone.core.push.noticeMayNavigate
import app.solstone.core.push.noticePendingAfterNavigation
import app.solstone.core.push.noticeRead
import app.solstone.core.push.noticeScope
import app.solstone.core.push.noticeSelectionConsumes
import app.solstone.core.push.noticeTurn
import app.solstone.core.push.rememberNoticeTap
import app.solstone.observer.formfactor.phone.LocalPhoneNoticeDoor
import app.solstone.observer.formfactor.phone.LocalPhoneRemoval
import app.solstone.observer.formfactor.phone.PhoneRemoval
import app.solstone.observer.formfactor.phone.PhoneNoticeDoor
import app.solstone.core.push.journalPushRepair
import app.solstone.core.push.journalPushPickerResult
import app.solstone.core.push.JournalPushPickerAction
import app.solstone.core.push.JournalPushRepairAction
import app.solstone.core.push.JournalPushRepairMemory
import app.solstone.core.push.PushDeliveryState
import app.solstone.observer.harness.PhoneFreshPairPlan
import app.solstone.observer.harness.freshPairResultIsCurrent
import app.solstone.observer.harness.phoneDeviceChoicePending
import app.solstone.observer.harness.planPhoneFreshPair
import app.solstone.observer.formfactor.phone.PhoneJournalNotificationRow
import app.solstone.observer.formfactor.phone.PhoneMigrationDeviceList
import org.unifiedpush.android.connector.UnifiedPush
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal enum class PhoneDeviceChoiceRecoveryAction {
    SHOW_CURRENT,
    REFRESH_CLIENTS,
    RESUME_DECISION,
    HIDE,
}

internal fun phoneDeviceChoiceRecoveryAction(stage: PairingMigrationStage?): PhoneDeviceChoiceRecoveryAction = when (stage) {
    PairingMigrationStage.SKIPPED_NO_OTHER_CLIENT -> PhoneDeviceChoiceRecoveryAction.HIDE
    PairingMigrationStage.AWAITING_SELECTION -> PhoneDeviceChoiceRecoveryAction.REFRESH_CLIENTS
    PairingMigrationStage.READY_TO_SUBMIT,
    PairingMigrationStage.SUBMITTED_UNKNOWN -> PhoneDeviceChoiceRecoveryAction.RESUME_DECISION
    else -> PhoneDeviceChoiceRecoveryAction.SHOW_CURRENT
}

class PhoneShellActivity : ComponentActivity() {
    private lateinit var container: ObserverAppContainer
    private lateinit var sourcesViewModel: SourcesViewModel
    private lateinit var statusViewModel: PhoneStatusViewModel
    private lateinit var statusHost: PhoneStatusHost
    private lateinit var stores: SyncStores
    private lateinit var pairingViewModel: PhonePairingViewModel
    private var keyedViewer by mutableStateOf<KeyedViewer?>(null)
    private var confirmedKeyed by mutableStateOf<KeyedSetup.StoredPairing?>(null)
    private var keyedProbeDone by mutableStateOf(false)
    private var keyedVacant by mutableStateOf(false)
    private var hasCameraPermission by mutableStateOf(false)
    private var captureOwnerToken: Long = -1L
    private val notificationPrompt by lazy { NotificationPromptStore(this) }
    private val photoLocationPrompt by lazy { PhotoLocationPromptStore(this) }
    private val intake: PhoneIntakeController get() = (application as PhoneApplication).intake
    private var photoLocationState by mutableStateOf(PhotoLocationAccessState.NOT_AVAILABLE)
    private var photoLocationPrePromptHandled by mutableStateOf(false)
    private var photoLocationRequestInFlight by mutableStateOf(false)
    private var pendingPhotoLocationAction: PendingPhotoLocationAction? = null
    private var passiveRuntimesAttached = false
    private val heldSocialJoinStore by lazy {
        PhoneJournalTestHooks.heldInviteStoreOverride ?: PhoneHeldSocialJoinStore(this)
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun webTiles(): WebTileSessions = (application as PhoneApplication).webTiles

    /** The open order's Android side. */
    internal val webTileOpener by lazy {
        WebTileOpener(object : WebTileLaunchPort {
            override fun platformShortfall(): String? = SolstoneTileHost.platformShortfall(
                Build.VERSION.SDK_INT,
                runCatching { androidx.webkit.WebViewCompat.getCurrentWebViewPackage(this@PhoneShellActivity)?.versionName }.getOrNull(),
            )
            override fun checkNow(done: (TilesFresh?) -> Unit) = (application as PhoneApplication).tilePins.checkNow(done)
            override fun deviceLock(): Boolean = ::dashboardLock.isInitialized && dashboardLock.enabled && dashboardLock.available
            override fun confirmUnlock(valid: () -> Boolean, done: (Boolean) -> Unit) {
                if (::dashboardLock.isInitialized) dashboardLock.confirmForTile(valid, done) else done(false)
            }
            override fun openPinPath(): Boolean = openJournalAt(WebTileSessions.MANAGE_PATH)
            override fun showNotice(notice: WebTileNotice) {
                val view = Intent(this@PhoneShellActivity, WebTileActivity::class.java)
                    .putExtra(WebTileActivity.EXTRA_NOTICE, notice.wire)
                if (!startTileBeside(view)) startActivity(view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            override fun begin(request: WebTileOpenRequest, result: (WebTileOpenResult) -> Unit) {
                webTiles().open(request, result)
            }
            override fun dashboardAdmitted(): Boolean {
                if (!journalOpen || !::dashboardLock.isInitialized || dashboardLock.covered) return false
                // A page that never reported its cover reads covered, and every tile.open then takes the PIN path.
                if (dashboardLock.pageCovered) PhoneDiagLog.appendRaw("tiles: dashboard open with the page covered")
                return dashboardLock.canRevealTile
            }
            override fun lockEpoch(): Long = webTiles().lockEpoch
            override fun epochAfterRead(start: Long, fresh: TilesFresh?) = webTiles().epochAfterRead(start, fresh)
            override fun tilesSeenOn(): Boolean = (application as PhoneApplication).tilePins.seenOn
            override fun post(task: () -> Unit) {
                mainHandler.post(task)
            }
            override fun postDelayed(delayMs: Long, task: () -> Unit) {
                mainHandler.postDelayed(task, delayMs)
            }
        })
    }
    private var ageHeld = false
    private var recreatingForAgeClear = false
    private val statusListener: (PhoneStatusSnapshot) -> Unit = { snapshot ->
        mainHandler.post { if (::statusViewModel.isInitialized) statusViewModel.publish(snapshot) }
    }
    private val playServicesAvailabilityCache = PlayServicesAvailabilityCache(
        clockMs = android.os.SystemClock::elapsedRealtime,
        probe = {
            com.google.android.gms.common.GoogleApiAvailabilityLight.getInstance()
                .isGooglePlayServicesAvailable(this@PhoneShellActivity) == com.google.android.gms.common.ConnectionResult.SUCCESS
        },
    )
    private val storeRecoveryListener: () -> Unit = {
        wishStoreRefreshEpoch++
        if (::sourcesViewModel.isInitialized) sourcesViewModel.refresh()
        if (::statusViewModel.isInitialized) statusViewModel.refresh()
    }
    private var wishStoreRefreshEpoch by mutableStateOf(0L)
    @Volatile internal var lastScreenVisibilityForTest: PhoneScreenVisibility = PhoneScreenVisibility.Hidden
        private set
    internal val importPollTicksForTest = java.util.concurrent.atomic.AtomicInteger(0)
    internal val intakePollTicksForTest = java.util.concurrent.atomic.AtomicInteger(0)
    internal val watchPollTicksForTest = java.util.concurrent.atomic.AtomicInteger(0)
    private var appNotificationsAllowed by mutableStateOf(false)
    private var journalChannelBlocked by mutableStateOf(false)
    private var notificationTestSent by mutableStateOf(false)
    private var notificationTestFailed by mutableStateOf(false)
    private var noticeTestInFlight = false
    private var noticeTestInFlightEpoch = 0L
    private var noticeTestEpoch = 0L
    private var noticeTestJob: kotlinx.coroutines.Job? = null
    private var noticeSupportedScope by mutableStateOf<String?>(null)
    private var noticeSupportProbeScope: String? = null
    private var noticeSupportProbeJob: kotlinx.coroutines.Job? = null
    private var journalNotificationRow by mutableStateOf<PhoneJournalNotificationRow?>(null)
    private var journalTarget by mutableStateOf<JournalSheetTarget>(JournalSheetTarget.Normal())
    private var pendingSetupRequest by mutableStateOf(false)
    private var pendingTileId by mutableStateOf<String?>(null)
    private var pendingJournalLinkPath by mutableStateOf<String?>(null)
    private var pendingSocialJoinOpen by mutableStateOf(false)
    private var pendingJournalRootOpen by mutableStateOf(false)
    private var inviteSaveFailed by mutableStateOf(false)
    private var invalidJournalLink by mutableStateOf(false)
    internal lateinit var dashboardLock: DashboardDeviceLock
        private set
    private var journalOpen by mutableStateOf(false)
    private var journalOpenSequence by mutableStateOf(0L)
    private var journalVisitedPath: String? = null
    /** Whose page [journalVisitedPath] is. */
    private var journalVisitedOn: Any? = null
    /** Counts the times the owner went for the journal. Resting beside Home isn't one. */
    private var journalAsked by mutableStateOf(0L)
    /** Beside Home, and whether a page is open on top of it. Null on one side. */
    private var journalResting by mutableStateOf<PhoneJournalPlace.Resting?>(null)
    /** The owner went for the journal and no page has answered yet, so a bad pairing may open the scanner. */
    private var journalAnswerDue = false
    /** A pairing the resting journal couldn't use. The right side shows status until the owner goes for it. */
    private var journalRestRefused by mutableStateOf<Any?>(null)
    private var incomingDetail by mutableStateOf<Pair<Long, PhoneRoute>?>(null)
    /** Incremented when a notification or widget tap asks to open the Status Pane while warm. */
    private var incomingStatusOpen by mutableStateOf(0L)
    /** The [incomingDetail] that takes the journal's place on one side. Any other opens behind it. */
    private var routeOverJournal by mutableStateOf(0L)
    private var pendingNotice by mutableStateOf<NoticePending?>(null)
    private var noticeStateId by mutableStateOf<String?>(null)
    private var noticeRetryEpoch by mutableStateOf(0)
    private var noticeWatchEpoch by mutableStateOf(0)
    private var noticeHoldForRetry by mutableStateOf(false)
    private var noticeGate = NoticeReadGate(covered = true, clearedSinceCover = false)
    private var journalPushOn by mutableStateOf(false)
    private var journalDeliveredBy by mutableStateOf<String?>(null)
    private var pushFactsExecutor: ExecutorService? = null
    private var pushDeliveryUnsubscribe: (() -> Unit)? = null
    @Volatile private var pushFactsStopped = false
    private var repairMemory = JournalPushRepairMemory()
    private var importBinding by mutableStateOf(PhoneImportBinding())
    private var intakeSnapshot by mutableStateOf(PhoneIntakeSnapshot())
    private var heldSegmentsRequested = false
    private var heldFailedSegments by mutableStateOf<Pair<SegmentDestination, List<HeldFailedSegmentUi>>?>(null)
    private var calendarPaneState by mutableStateOf(PhoneCalendarPaneState())
    private var obsidianPaneState by mutableStateOf(PhoneObsidianState())
    private var screenshotsPaneState by mutableStateOf(PhoneScreenshotsState())
    private var foldersPaneState by mutableStateOf(PhoneFoldersState())
    private var pendingRegrantFolderId: String? = null
    /** Picked while the launch was held, for the one after it. */
    private var heldFolderPick: Uri? = null
    private val foldersPickerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val picked = result.data?.data?.takeIf { result.resultCode == RESULT_OK }
        if (ageHeld && picked != null) heldFolderPick = picked else handOnFolderPick(picked)
    }
    private fun handOnFolderPick(picked: Uri?) {
        val regrantId = pendingRegrantFolderId
        pendingRegrantFolderId = null
        onFolderPicked(
            picked = picked,
            regrantFolderId = regrantId,
            add = { uri -> FoldersRuntimes.current?.addFolder(uri) },
            regrant = { id, uri -> FoldersRuntimes.current?.regrantFolder(id, uri) },
        )
    }
    private fun launchFoldersPicker(regrantFolderId: String? = null) {
        pendingRegrantFolderId = regrantFolderId
        foldersPickerLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            putExtra(
                android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments"),
            )
        })
    }
    private fun attachFoldersUi() {
        val source = FoldersRuntimes.current ?: return
        fun publish() {
            foldersPaneState = source.ui.toPane()
            refreshIntake()
        }
        publish()
        source.setListener { mainHandler.post { publish() } }
    }
    private fun FoldersUi.toPane() = PhoneFoldersState(
        folders = folders,
        facets = facets,
        facetsState = facetsState,
        capability = capability,
        folderPhotosCapability = folderPhotosCapability,
        pickerNotice = when (val n = pickerNotice) {
            FolderPickerNotice.None -> PhoneFoldersPickerNotice.None
            is FolderPickerNotice.AlreadyAdded -> PhoneFoldersPickerNotice.AlreadyAdded(n.folderId, n.folderName)
            is FolderPickerNotice.ProviderRefused -> PhoneFoldersPickerNotice.ProviderRefused(n.folderName)
        },
        checking = checking,
        pendingCount = pendingCount,
        newlyAddedFolderId = newlyAddedFolderId,
        isChoiceUnsaved = isChoiceUnsaved,
        isAddRefused = isAddRefused,
    )
    private val screenshotsFolderLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) result.data?.data?.let { ScreenshotsRuntimes.current?.choose(it) }
    }
    private fun chooseScreenshotsFolder() {
        screenshotsFolderLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            putExtra(
                android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                screenshotsPickerUri(),
            )
        })
    }
    /** Opens the picker where this phone saves screenshots, so A4's "use this folder" is true. */
    private fun screenshotsPickerUri(): android.net.Uri {
        @Suppress("DEPRECATION")
        val storage = android.os.Environment.getExternalStorageDirectory()
        val folder = app.solstone.core.screenshots.screenshotsPickerFolder { relative ->
            runCatching { java.io.File(storage, relative).takeIf { it.isDirectory }?.lastModified() }.getOrNull()
        }
        return android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:$folder",
        )
    }
    private fun attachScreenshotsUi() {
        val source = ScreenshotsRuntimes.current ?: return
        fun publish() { screenshotsPaneState = source.ui.toPane() }
        publish()
        source.setListener { mainHandler.post { publish() } }
    }
    private fun ScreenshotUi.toPane() = PhoneScreenshotsState(
        accessGranted = accessGranted,
        accessLost = accessLost,
        folderName = folderName,
        folderPath = folderPath,
        enabled = enabled,
        paused = paused,
        sourcePaused = sourcePaused,
        confirmed = confirmed,
        reconfirm = reconfirm,
        firstSetUp = firstSetUp,
        history = history,
        counting = counting,
        countFailed = countFailed,
        previewCount = previewCount,
        backfillDone = backfillDone,
        backfillTotal = backfillTotal,
        lastChecked = lastChecked,
        waiting = waiting,
        capability = capability,
        refusedSize = refusedSize,
        refusedUnread = refusedUnread,
        isChoiceUnsaved = isChoiceUnsaved,
        isChoiceNotSaved = isChoiceNotSaved,
        isUnread = isUnread,
    )
    /** Open the journal at [path]; refuses unpaired, mark-unconfirmed, or refused pairings without sticking [journalOpen]. */
    internal fun openJournalAt(path: String): Boolean {
        val validated = validInAppJournalOpenPath(path) ?: return false
        return openJournalTarget(JournalSheetTarget.Path(validated))
    }

    /** A tile's record link or `manage in tiles`, through the tile-record rule, not the push rule. */
    internal fun openJournalAtTileRecord(path: String): Boolean {
        val validated = WebTileRecordPath.valid(path) ?: return false
        return openJournalTarget(JournalSheetTarget.TileRecord(validated))
    }

    private fun isPairingRefused(committed: PairingGraphSnapshot.Committed): Boolean =
        committed.home.state == IdentityState.REVOKED ||
            stores.pairingRefusalStore?.refusedFor(committed.pairing) == true

    private fun currentKeyedBrowserHost(): KeyedJournalBrowserHost? {
        PhoneJournalTestHooks.keyedBrowserHostOverride?.let { return it }
        if (!::pairingViewModel.isInitialized || pairingViewModel.approval == null || !::stores.isInitialized) return null
        return LiveKeyedJournalBrowserHost(stores.keyedJournal(), pairingViewModel.approval!!, stores)
    }

    private fun currentKeyedViewer(): KeyedViewer? = currentKeyedBrowserHost()?.currentAdmittedViewer()

    /** The owner went for the journal: a tap, a link or a notice. */
    private fun showJournal() {
        journalOpenSequence++
        journalOpen = true
        journalAnswerDue = true
        bringJournalForward()
    }

    private fun bringJournalForward() {
        journalAsked++
        journalRestRefused = null
        if (::dashboardLock.isInitialized) dashboardLock.unlockWanted = true
    }

    /**
     * The journal takes its place beside Home. It never closes what is open there, takes focus or asks
     * for an unlock. A page kept from before stays as it was. A new one opens where the last was only
     * when no lock stands in front of it.
     */
    private fun restJournal(pairing: Any?) {
        if (journalOpen) return
        val place = journalVisitedPath?.takeIf {
            pairing != null && journalVisitedOn == pairing && dashboardLock.activeView == null && dashboardLock.placeIsOpen
        }
        keyedViewer = currentKeyedViewer()
        journalTarget = if (place != null) JournalSheetTarget.Path(place) else JournalSheetTarget.Normal()
        journalOpenSequence++
        journalOpen = true
    }

    /** What the owner did in the journal may have changed what Home shows. */
    private fun afterJournal(keyed: Boolean) {
        dashboardLock.unlockWanted = false
        triggerImportReconciliation()
        (application as PhoneApplication).sourcesCatalog.refresh(force = true)
        if (keyed) SyncScheduler.enqueueFollowUp(applicationContext, phoneSpec.stream)
    }

    /** Something else takes the screen. Beside Home it opens on top, so the journal stays. */
    private fun closeJournalSheet() {
        if (journalResting != null) return
        journalOpen = false
        keyedViewer = null
    }

    private fun openPairingRepairFromJournalSheet(keyed: Boolean = false) {
        val asked = journalAnswerDue
        journalAnswerDue = false
        if (journalResting != null && !asked) {
            journalRestRefused = keyedViewer?.pairing
                ?: (displayedSnapshot() as? PairingGraphSnapshot.Committed)?.pairing
            journalOpen = false
            keyedViewer = null
            clearPendingNotice()
            return
        }
        journalOpen = false
        keyedViewer = null
        clearPendingNotice()
        if (keyed || displayedSnapshot() !is PairingGraphSnapshot.Committed) return
        pairingViewModel.dispatch(PhonePairingEvent.OpenScan, container.controller, stores)
    }

    private fun openJournalTarget(target: JournalSheetTarget): Boolean {
        val currentViewer = currentKeyedViewer()
        if (currentViewer != null && !AgeSignalGate.closed()) {
            keyedViewer = currentViewer
            journalTarget = target
            journalVisitedPath = null
            showJournal()
            return true
        }
        val committed = (PhoneJournalTestHooks.pairingSnapshotOverride ?: stores.publisher.currentSnapshot())
            as? PairingGraphSnapshot.Committed ?: return false
        val confirmed = confirmedFor(
            JournalConfirmationPolicy.consults,
            stores.journalConfirmationStore,
            committed.home.clientCertFingerprint,
        )
        if (!confirmed) return false
        if (isPairingRefused(committed)) return false
        journalTarget = target
        journalVisitedPath = null
        showJournal()
        return true
    }

    internal fun isJournalOpenForTest(): Boolean = journalOpen
    internal fun isPairingOpenForTest(): Boolean =
        pairingViewModel.approval?.panel != null || pairingViewModel.pairingState.session !is PhonePairingSession.Closed
    internal fun journalOpenSequenceForTest(): Long = journalOpenSequence

    private fun openScreenshots() {
        incomingDetail = ((incomingDetail?.first ?: 0L) + 1L) to app.solstone.observer.formfactor.phone.PhoneRoute.SourceDetail("screenshots")
    }
    private val obsidianFolderLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) result.data?.data?.let { ObsidianRuntimes.current?.choose(it) }
    }
    private fun chooseObsidianFolder() {
        obsidianFolderLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments"))
        })
    }
    private fun enableObsidian() {
        val source = ObsidianRuntimes.current
        if (source == null || !source.ui.configured || source.ui.fault == "access_lost") chooseObsidianFolder()
        else source.turnOn()
    }
    private fun attachObsidianUi() {
        val source = ObsidianRuntimes.current ?: return
        fun publish() {
            val value = source.ui
            obsidianPaneState = PhoneObsidianState(
                configured = value.configured, enabled = value.enabled, paused = value.paused,
                settingUp = value.settingUp, vault = value.vault, lastChecked = value.lastChecked,
                pending = value.pending, initialDone = value.initialDone, initialTotal = value.initialTotal,
                tooLarge = value.tooLarge, unavailable = value.unavailable, fault = value.fault,
                persistedReadFailure = value.persistedReadFailure, turnOffFirst = value.turnOffFirst,
                capability = value.capability, warningVault = value.warning?.vault,
                warningDevice = value.warning?.device, warningDate = value.warning?.lastSynced,
                isChoiceUnsaved = value.isChoiceUnsaved,
            )
        }
        publish()
        source.setListener { mainHandler.post { publish() } }
    }

    private val importWork = java.util.concurrent.Executors.newSingleThreadExecutor { java.lang.Thread(it, "import-pane").apply { isDaemon = true } }
    private fun submitImportWork(task: () -> Unit): Boolean = submitOnExecutor(importWork, task)
    @Volatile private var lastKnownOnlineForImports = true
    private val importsRefreshChannel by lazy {
        CoalescedRefreshChannel(
            submit = ::submitImportWork,
            read = {
                readImportPane(
                    intake = ImportIntake.get(this),
                    stores = stores,
                    pairingFact = container.controller.pairingFact(),
                    awaitingConfirmation = phoneAwaitingMarkConfirmation(this),
                    online = lastKnownOnlineForImports,
                )
            },
            publish = { state -> runOnUiThread { importBinding = PhoneImportBinding(state, importActions) } },
        )
    }
    private val intakeRefreshChannel by lazy {
        CoalescedRefreshChannel(
            submit = ::submitImportWork,
            read = {
                val rows = runCatching {
                    container.persistenceDatabase().segmentDao().allIntake()
                }.getOrDefault(emptyList())
                val map = rows.associateTo(LinkedHashMap()) {
                    it.sourceId to PhoneIntakeReading(it.total, it.startedAt, it.lastAt)
                }
                val folderSummaries = FoldersRuntimes.current?.ui?.folders.orEmpty()
                val folderTotal = folderSummaries.sumOf { it.itemsTakenIn }
                val folderLast = folderSummaries.mapNotNull { it.lastTakenInMs }.maxOrNull()
                val folderStarted = folderSummaries.mapNotNull { it.lastTakenInMs }.minOrNull()
                if (folderTotal > 0L && folderLast != null && folderStarted != null) {
                    map[app.solstone.core.sources.FOLDERS_SOURCE_ID] =
                        PhoneIntakeReading(folderTotal, folderStarted, folderLast)
                }
                PhoneIntakeSnapshot(map)
            },
            publish = { next -> runOnUiThread { intakeSnapshot = next } },
        )
    }
    private val reconcileInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val reconcilePendingAgain = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lastImportProgressRefreshMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastImportProgressPhase = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private var importProgressListener: ((ImportUploadProgressEvent) -> Unit)? = null
    private val pickPhotos = registerForActivityResult(PickMultipleVisualMediaWithLocation()) { uris -> takePicked(uris) }
    private val pickExport = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> uri?.let { takePicked(listOf(it)) } }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> takePicked(uris) }
    private val importActions by lazy {
        PhoneImportActions(
            onPickPhotos = {
                pickPhotos.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            },
            onPickFolder = { pickExport.launch(null) },
            onPickFiles = { pickFiles.launch(arrayOf("*/*")) },
            onMoreImports = { openJournalAt(JOURNAL_IMPORT_PATH) },
            onReviewInJournal = { importId ->
                if (app.solstone.platform.persistence.room.isValidAsciiImportId(importId)) {
                    openJournalAt("/app/import/$importId")
                }
            },
            onOpenRecentImport = { importId ->
                if (app.solstone.platform.persistence.room.isValidAsciiImportId(importId)) {
                    openJournalAt("/app/import/$importId")
                }
            },
            onSendAgain = { id ->
                submitImportWork {
                    val change = ImportIntake.get(this).store.sendAgain(id)
                    if (change == app.solstone.platform.persistence.room.ImportChange.DONE) {
                        ImportUploadScheduler.scheduleForImports(this)
                    }
                    importChangeText(change)?.let(::showImportNotice)
                    refreshImports()
                    if (::statusViewModel.isInitialized) {
                        runOnUiThread { statusViewModel.refresh() }
                    }
                }
            },
            onRemove = { id ->
                submitImportWork {
                    val change = ImportIntake.get(this).store.remove(id)
                    importChangeText(change)?.let(::showImportNotice)
                    refreshImports()
                    if (::statusViewModel.isInitialized) {
                        runOnUiThread { statusViewModel.refresh() }
                    }
                }
            },
            onCancel = { id ->
                submitImportWork {
                    ImportUploadCancelReceiver.cancelImportItem(this, id)
                    refreshImports()
                    if (::statusViewModel.isInitialized) {
                        runOnUiThread { statusViewModel.refresh() }
                    }
                }
            },
            onRetry = { id ->
                submitImportWork {
                    val change = ImportIntake.get(this).store.retry(id)
                    if (change == app.solstone.platform.persistence.room.ImportChange.DONE) {
                        ImportUploadScheduler.scheduleForImports(this)
                    }
                    importChangeText(change)?.let(::showImportNotice)
                    refreshImports()
                    if (::statusViewModel.isInitialized) {
                        runOnUiThread { statusViewModel.refresh() }
                    }
                }
            },
            onDismissInterrupted = {
                ImportIntake.get(this).dismissInterrupted()
                refreshImports()
            },
            onIntakeSeen = { submission ->
                ImportIntake.get(this).consumeFinished(submission)
                refreshImports()
            },
            onOpenScreenshots = { openScreenshots() },
            onPaneEntered = { triggerImportReconciliation() },
        )
    }

    private fun triggerImportReconciliation() {
        if (!::container.isInitialized) return
        if (!reconcileInFlight.compareAndSet(false, true)) {
            reconcilePendingAgain.set(true)
            return
        }
        val accepted = submitImportWork {
            try {
                do {
                    reconcilePendingAgain.set(false)
                    val changed = runCatching {
                        app.solstone.platform.work.reconcileReviewImportsForPairing(
                            stores = stores,
                            importStore = ImportIntake.get(this).store,
                        )
                    }.getOrDefault(false)
                    runCatching { ImportUploadScheduler.resumePendingLargeImports(this) }
                    refreshImports()
                    if (changed && ::statusViewModel.isInitialized) {
                        runOnUiThread { statusViewModel.refresh() }
                    }
                } while (reconcilePendingAgain.getAndSet(false))
            } finally {
                reconcileInFlight.set(false)
                if (reconcilePendingAgain.getAndSet(false)) {
                    triggerImportReconciliation()
                }
            }
        }
        if (!accepted) {
            reconcileInFlight.set(false)
            reconcilePendingAgain.set(false)
        }
    }

    private fun showImportNotice(text: String) {
        runOnUiThread { android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show() }
    }

    /** Picking is the owner's own act, so picked items go straight to intake. */
    private fun takePicked(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { uris.distinct().map { contentResolver.intakeItemFor(it) } }
            ImportIntake.get(applicationContext).submit(items) { refreshImports() }
        }
        refreshImports()
    }

    private fun refreshImports() {
        if (!::container.isInitialized) return
        val keyedEnabled = ::stores.isInitialized && stores.keyedEnabled
        val keyedAlive = keyedEnabled &&
            (stores.keyedJournal().observed.value as? KeyedJournal.Admission)?.isAlive() == true
        val statusOnline = if (::statusViewModel.isInitialized) {
            (statusViewModel.statusState as? LoadState.Loaded)?.value?.status?.online ?: true
        } else {
            true
        }
        lastKnownOnlineForImports = isJournalConnectivityOnline(
            statusOnline = statusOnline,
            keyedSyncEnabled = keyedEnabled,
            ageGateClosed = AgeSignalGate.closed(),
            keyedAdmissionAlive = keyedAlive,
        )
        importsRefreshChannel.trigger()
    }

    private fun refreshIntake() {
        if (!::container.isInitialized) return
        intakeRefreshChannel.trigger()
    }

    private fun refreshHeldFailedSegments() {
        if (!::container.isInitialized) return
        heldSegmentsRequested = true
        submitImportWork {
            val destination = stores.segmentDestination(applicationContext, loadOffline = true)
            val items = runCatching {
                val dao = container.persistenceDatabase().segmentDao()
                dao.unfixableFailedSegments(destination.instanceId).map { row ->
                    val fileSources = dao.filesBySegmentId(row.id).map { it.sourceId }
                    val primary = app.solstone.core.model.PrimarySegmentSource.resolve(fileSources)
                        ?: row.stream
                    val normalizedSource =
                        if (primary == app.solstone.core.watch.courier.WatchCourierProtocol.SOURCE_ID_WATCH_AUDIO) {
                            app.solstone.core.watch.courier.WatchCourierStrings.WATCH
                        } else {
                            primary
                        }
                    HeldFailedSegmentUi(
                        segmentId = row.id,
                        primarySourceId = normalizedSource,
                        capturedEpochMs = row.displayEpochMs,
                        reasonCode = row.lastError ?: row.lastStatusCode?.let { "HTTP $it" },
                        attemptCount = row.attemptCount,
                        removable = destination.canRemove && row.removable,
                    )
                }
            }.onFailure { error ->
                android.util.Log.w("PhoneShellActivity", "failed to load held segments: ${error.javaClass.simpleName}")
            }.getOrDefault(emptyList())
            runOnUiThread {
                if (destination == stores.segmentDestination(applicationContext)) {
                    heldFailedSegments = destination to items
                }
            }
        }
    }

    private fun retireHeldFailedSegment(segmentId: String, onDone: (Boolean) -> Unit) {
        if (!::container.isInitialized) {
            onDone(false)
            return
        }
        if (!submitImportWork {
            val retirer = app.solstone.platform.persistence.room.FailedSegmentRetirer(
                spoolRoot = container.spoolDirectory(),
                dao = container.persistenceDatabase().segmentDao(),
            )
            val result = runCatching {
                stores.retireFailedSegment(segmentId, retirer) { stores.segmentDestination(applicationContext) }
            }
                .onFailure { error ->
                    android.util.Log.w("PhoneShellActivity", "failed to retire held segment: ${error.javaClass.simpleName}")
                }
                .getOrDefault(app.solstone.platform.persistence.room.FailedSegmentRetirementResult.IoError)
            val retired = result == app.solstone.platform.persistence.room.FailedSegmentRetirementResult.Retired
            if (retired) {
                ObsidianRuntimes.current?.observeDelivery()
                ScreenshotsRuntimes.current?.observeDelivery()
            }
            refreshHeldFailedSegments()
            runOnUiThread {
                if (::statusViewModel.isInitialized) {
                    statusViewModel.refresh()
                }
                onDone(retired)
            }
        }) {
            onDone(false)
        }
    }

    private val screenConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val generation = System.nanoTime()
            ObserverForegroundService.offerScreenConsent(
                app.solstone.platform.fgs.ScreenConsentToken(result.resultCode, data, generation),
            )
            val intent = Intent(this, ObserverForegroundService::class.java).apply {
                putExtra(ObserverForegroundService.EXTRA_SCREEN_CONSENT, generation)
            }
            androidx.core.content.ContextCompat.startForegroundService(this, intent)
            sourcesViewModel.refresh()
        }
    }
    /**
     * What the last `check connection` found, cleared when the shell leaves the foreground.
     *
     * ⚠ The result answers "what happened when I just tapped this," so it does not outlive the
     * session that tapped it. Left standing it can sit under a `connection` row that has since
     * gone the other way, which is worse than showing nothing.
     */
    private var connectionCheck by mutableStateOf<String?>(null)
    private var migrationRefreshEpoch by mutableStateOf(0L)
    /**
     * Re-establish intake on resume — ⛔ **without deciding, on the owner's behalf, that they want
     * it.**
     *
     * 🔴 This called `ensureObserving()`, which sets `desiredOn = true`. So an owner who pressed
     * **`stop intake`** in the notification had that choice thrown away the next time they opened
     * the app: the shade said `off`, the screen said `setting up`, and nothing had asked them.
     * Caught on video — the Play demonstration showed the stop control working and then the app
     * undoing it eight seconds later, which is also the beat a reviewer is watching hardest.
     *
     * ✅ `reconcile` is the honest verb: it returns immediately when `desiredOn` is false, and
     * otherwise brings the service back up for whatever the owner has already asked for. Turning a
     * source on is what asks — see [onSourceWish].
     */
    private val startWhenReady = object : Runnable {
        override fun run() {
            if (container.recoveryCompleted) {
                intake.startWhenReadyOnResume(container)
                requestNotificationsOnce()
            } else {
                mainHandler.postDelayed(this, RECOVERY_POLL_INTERVAL_MS)
            }
        }
    }

    private fun displayedSnapshot(): PairingGraphSnapshot =
        PhoneJournalTestHooks.pairingSnapshotOverride ?: stores.publisher.currentSnapshot()

    private fun hasCamera(): Boolean =
        checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun isAwaitingMarkConfirmation(): Boolean =
        awaitingMarkConfirmation(
            JournalConfirmationPolicy.consults,
            displayedSnapshot(),
            stores.journalConfirmationStore,
        )

    // Only a newly created root VIEW has the default shell underneath its pairing flow.
    // Warm arrivals keep their existing task/navigation. Persist this across rotation, not links.
    private var initialPairingTask = false

    private fun consumeInitialPairingTask() {
        if (!initialPairingTask || isFinishing || isDestroyed) return
        val main = Intent(applicationContext, PhoneShellActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            if (pairingViewModel.approval != null) putExtra(EXTRA_RETURN_FROM_PAIRING, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        initialPairingTask = false
        // Clearing activities alone can retain the old task's base VIEW intent.
        finishAndRemoveTask()
        applicationContext.startActivity(main)
    }

    private val authTabLauncher = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        when (result.resultCode) {
            AuthTabIntent.RESULT_OK -> {
                val uri = result.resultUri?.toString()
                if (uri == null || !JournalAuthCallbackBus.deliver(uri)) {
                    JournalAuthCallbackBus.notifyAuthTabClosed(refusedReason = "callback_mismatch")
                }
            }
            AuthTabIntent.RESULT_CANCELED -> {
                JournalAuthCallbackBus.notifyAuthTabClosed(refusedReason = null)
            }
            else -> {
                JournalAuthCallbackBus.notifyAuthTabClosed(refusedReason = "auth_tab_failed")
            }
        }
    }

    private fun launchAuthBrowser(authorizeUrl: String, callbackScheme: String): Boolean {
        val uri = runCatching { Uri.parse(authorizeUrl) }.getOrNull() ?: return false
        val customTabsPkg = runCatching { CustomTabsClient.getPackageName(this, null) }.getOrNull()
        if (customTabsPkg != null && runCatching { CustomTabsClient.isAuthTabSupported(this, customTabsPkg) }.getOrDefault(false)) {
            val authTab = AuthTabIntent.Builder().build()
            authTab.intent.setPackage(customTabsPkg)
            return runCatching {
                authTab.launch(authTabLauncher, uri, callbackScheme)
                true
            }.getOrDefault(false)
        }
        if (customTabsPkg != null) {
            val customTabs = CustomTabsIntent.Builder().build()
            customTabs.intent.setPackage(customTabsPkg)
            return runCatching {
                customTabs.launchUrl(this, uri)
                true
            }.getOrDefault(false)
        }
        return runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        }.getOrDefault(false)
    }

    private fun currentInvite(): String? = when (val target = journalTarget) {
        is JournalSheetTarget.Normal -> target.heldSpaceRef
        is JournalSheetTarget.SocialJoin -> target.spaceRef
        else -> null
    }

    // A replacement can be saved before Compose advances the sheet's navigation sequence.
    private fun isCurrentInvite(spaceRef: String): Boolean =
        journalOpen && !pendingSocialJoinOpen && currentInvite() == spaceRef

    private fun clearCurrentInvite(spaceRef: String): HeldInviteClear {
        if (!isCurrentInvite(spaceRef)) return HeldInviteClear.Mismatch
        return heldSocialJoinStore.clearIfMatches(spaceRef)
    }

    private fun currentNoticeScope(): String {
        val override = PhoneJournalTestHooks.pairingSnapshotOverride
        val pairing = if (override != null) {
            (override as? PairingGraphSnapshot.Committed)?.pairing
        } else {
            PhoneJournalTestHooks.keyedBrowserHostOverride?.let { host ->
                host.currentAdmittedViewer()?.pairing ?: host.peekConfirmedPairing()?.pairing
            } ?: stores.pushPairingGeneration(allowBlocking = false)
        }
        return noticeScope(pairing?.instanceId, pairing?.clientCertFingerprint)
    }

    private fun dropStaleNotice(nonce: String) {
        if (pendingNotice?.nonce != nonce) return
        pendingNotice = null
        noticeStateId = null
        noticeHoldForRetry = false
    }

    private fun showNoticeState(stateId: String) {
        noticeStateId = stateId
        incomingDetail = ((incomingDetail?.first ?: 0L) + 1L) to PhoneRoute.Notifications
    }

    private fun recordNoticeProbeSupport(probedScope: String, probe: NoticeProbe) {
        if (probedScope.isEmpty() || currentNoticeScope() != probedScope) return
        when (probe) {
            NoticeProbe.PageReady -> noticeSupportedScope = probedScope
            NoticeProbe.Unsupported, NoticeProbe.ApiWithoutPage -> {
                if (noticeSupportedScope == probedScope) noticeSupportedScope = null
            }
            NoticeProbe.Locked, NoticeProbe.Denied, NoticeProbe.Offline -> Unit
        }
    }

    private fun resetNoticeTestState(clearSupportedScope: Boolean = false) {
        noticeTestEpoch++
        noticeTestJob?.cancel()
        noticeTestJob = null
        noticeTestInFlight = false
        notificationTestSent = false
        notificationTestFailed = false
        if (clearSupportedScope) {
            noticeSupportedScope = null
            noticeSupportProbeJob?.cancel()
            noticeSupportProbeJob = null
            noticeSupportProbeScope = null
        }
    }

    private fun clearPendingNotice() {
        pendingNotice = null
        noticeStateId = null
        noticeHoldForRetry = false
    }

    /** A notice still waiting for its first try outlives the journal closing. */
    private fun clearNoticeOnClose() {
        if (!(noticeHoldForRetry && pendingNotice?.navigated == false)) clearPendingNotice()
    }

    private fun ensureNoticeSupportProbed() {
        val scope = currentNoticeScope()
        if (scope.isEmpty() || noticeSupportedScope == scope) return
        if (noticeSupportProbeJob?.isActive == true && noticeSupportProbeScope == scope) return
        val committed = displayedSnapshot() as? PairingGraphSnapshot.Committed
        if (committed != null) {
            val confirmed = confirmedFor(
                JournalConfirmationPolicy.consults,
                stores.journalConfirmationStore,
                committed.home.clientCertFingerprint,
            )
            if (!confirmed || isPairingRefused(committed)) return
        } else if (PhoneJournalTestHooks.pairingSnapshotOverride != null ||
            stores.authorizedPairing { !AgeSignalGate.closed() }?.keyed != true
        ) {
            return
        }
        noticeSupportProbeJob?.cancel()
        noticeSupportProbeScope = scope
        noticeSupportProbeJob = lifecycleScope.launch {
            try {
                val probe = withContext(Dispatchers.IO) {
                    PhoneJournalTestHooks.noticeProbeOverride?.invoke() ?: probePairedNotice(stores)
                }
                recordNoticeProbeSupport(scope, probe)
            } finally {
                if (noticeSupportProbeScope == scope) {
                    noticeSupportProbeScope = null
                }
            }
        }
    }

    private fun openEarlierNotices() {
        val scope = currentNoticeScope()
        if (scope.isEmpty()) return
        pendingNotice = rememberNoticeTap(
            current = pendingNotice,
            fromHistory = false,
            nonce = freshNoticeNonce(),
            scope = scope,
            openPath = "/app/notifications/",
        )
        noticeHoldForRetry = false
        noticeStateId = null
        noticeRetryEpoch++
    }

    private fun retryHeldNotice() {
        val pending = pendingNotice
        if (pending == null) {
            noticeHoldForRetry = false
            openEarlierNotices()
            return
        }
        // The page is already showing. Restart the selection watch without loading it again.
        if (pending.navigated && noticeItemPath(pending.openPath)) {
            noticeHoldForRetry = false
            noticeStateId = null
            noticeGate = noticeCovered()
            noticeWatchEpoch++
            return
        }
        noticeHoldForRetry = false
        pendingNotice = pending.copy(navigated = false)
        noticeRetryEpoch++
    }

    internal fun onNoticeReading(visible: Boolean, selection: NoticeSelection?): Boolean {
        val pending = pendingNotice
        noticeGate = if (!visible) {
            noticeCovered()
        } else {
            noticeRead(noticeGate, sheetVisible = true, selectionPresent = selection != null)
        }
        if (!noticeSelectionConsumes(noticeGate, visible, pending, selection)) return false
        if (pendingNotice?.nonce != pending?.nonce) return false
        pendingNotice = null
        return true
    }

    internal fun onNoticeRetired(shownPath: String) {
        val pending = pendingNotice ?: return
        if (pendingNotice?.nonce != pending.nonce) return
        pendingNotice = noticePendingAfterNavigation(pending, shownPath)
    }

    internal fun onNoticeDeparted(nonce: String) {
        val pending = pendingNotice ?: return
        if (pending.nonce != nonce || !pending.navigated) return
        pendingNotice = null
        noticeHoldForRetry = false
        if (noticeStateId == NOTICE_STATE_NOT_READY) noticeStateId = null
    }

    internal fun onNoticeInlineRetry() {
        val pending = pendingNotice ?: return
        if (!noticeHoldForRetry || pending.navigated) return
        noticeHoldForRetry = false
        if (noticeStateId == NOTICE_STATE_NOT_READY) noticeStateId = null
        pendingNotice = pending.copy(navigated = true)
    }

    internal fun onNoticeWatchTimedOut() {
        val pending = pendingNotice ?: return
        if (pendingNotice?.nonce != pending.nonce) return
        if (!pending.navigated || !noticeItemPath(pending.openPath)) return
        noticeHoldForRetry = true
        noticeStateId = NOTICE_STATE_NOT_READY
    }

    internal fun onNoticePageFailed() {
        val pending = pendingNotice ?: return
        if (pending.openPath == null) return
        // Beside Home the page is tried again by itself. The owner has been told once.
        if (noticeHoldForRetry && !pending.navigated) return
        noticeHoldForRetry = true
        pendingNotice = pending.copy(navigated = false)
        showNoticeState(NOTICE_STATE_NOT_READY)
    }

    internal fun noticeNonceForTest(): String? = pendingNotice?.nonce

    internal fun deliverIntentForTest(intent: Intent) {
        onNewIntent(intent)
    }

    internal fun dismissPairingForTest() {
        if (!::pairingViewModel.isInitialized || !::container.isInitialized || !::stores.isInitialized) return
        pairingViewModel.dispatch(PhonePairingEvent.Dismiss, container.controller, stores)
    }

    private fun acceptNoticeIntent(intent: Intent, fromHistory: Boolean) {
        if (!fromHistory) {
            pendingNotice = rememberNoticeTap(
                current = pendingNotice,
                fromHistory = false,
                nonce = freshNoticeNonce(),
                scope = intent.getStringExtra(JournalPushPoster.EXTRA_NOTICE_SCOPE).orEmpty(),
                openPath = intent.getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN),
                openRejected = intent.getBooleanExtra(JournalPushPoster.EXTRA_NOTICE_OPEN_REJECTED, false),
            )
            noticeHoldForRetry = false
            noticeRetryEpoch++
        }
        intent.action = null
        intent.removeExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN)
        intent.removeExtra(JournalPushPoster.EXTRA_NOTICE_SCOPE)
        intent.removeExtra(JournalPushPoster.EXTRA_NOTICE_OPEN_REJECTED)
        setIntent(intent)
    }

    /** The tile on the right, from the moment it was asked for. [DashboardDeviceLock.tileBeside]: its window is up. */
    private var sideTile by mutableStateOf<PhoneOpenTile?>(null)
    private var tileNumber = 0L
    private var tileAsked = 0L
    /** Null with one side, or while something else has the whole screen. */
    private var rightSide: Rect? = null
    /** What waits for the open tile's window to go. */
    private var afterTile: (() -> Unit)? = null
    private val tileReports = android.os.Messenger(
        android.os.Handler(android.os.Looper.getMainLooper()) {
            when (it.what) {
                WebTileSideActivity.LEFT -> dashboardLock.onTileLeft()
                WebTileSideActivity.LEFT_NO_MORE -> dashboardLock.onTileBack()
                // With something waiting, this is the tile that is going.
                WebTileSideActivity.UP -> if (afterTile == null) sideTile = sideTile?.copy(up = true)
            }
            true
        },
    )

    private val tilesOpenBeside: Boolean get() = Build.VERSION.SDK_INT >= WebTileSideActivity.MIN_SDK && rightSide != null

    private fun openTile(entry: WebTileEntry, tileId: String) {
        val pin = (application as PhoneApplication).tilePins.state.value.pins.firstOrNull { it.tileId == tileId }
        leaveTile()
        // A link to a tile this app doesn't know may come to nothing, so its page waits until there is one.
        if (!tilesOpenBeside || pin == null) {
            webTileOpener.open(entry, tileId) {}
            return
        }
        val tile = PhoneOpenTile(
            ++tileNumber,
            WebTileActivity.barText(pin.name.trim()),
            tileOriginLine(pin.origin)?.let(WebTileActivity::barText),
        )
        sideTile = tile
        tileAsked = SystemClock.uptimeMillis()
        // Its unlock needs this app in front.
        onceTileIsGone {
            webTileOpener.open(entry, tileId) {
                // It ended before it had a window: the owner didn't unlock, or the journal asks for its PIN.
                runOnUiThread { if (sideTile?.number == tile.number && !dashboardLock.tileBeside) sideTile = null }
            }
        }
    }

    private fun onceTileIsGone(then: () -> Unit) {
        if (dashboardLock.tileBeside) afterTile = then else then()
    }

    internal fun onTileInput() = dashboardLock.onTileInput()

    /** Starts [view] over the right side. False: the tile gets the whole screen, as it does on a phone. */
    internal fun startTileBeside(view: Intent): Boolean {
        val side = rightSide
        if (!tilesOpenBeside || side == null || !dashboardLock.resumed) {
            sideTile = null
            return false
        }
        val tile = sideTile ?: PhoneOpenTile(++tileNumber, "").also {
            sideTile = it
            tileAsked = SystemClock.uptimeMillis()
        }
        dashboardLock.openTileBeside()
        startActivity(
            view.setClass(this, WebTileSideActivity::class.java)
                .putExtra(WebTileSideActivity.EXTRA_SIDE, side.flattenToString())
                .putExtra(WebTileSideActivity.EXTRA_NAME, tile.title)
                .putExtra(WebTileSideActivity.EXTRA_ORIGIN, tile.origin)
                .putExtra(WebTileSideActivity.EXTRA_ASKED, tileAsked)
                .putExtra(WebTileSideActivity.EXTRA_HOME, tileReports),
        )
        return true
    }

    /** The tile goes. Its window is above this one in the app's own task, so coming to the front ends it. */
    private fun leaveTile() {
        if (sideTile == null) return
        sideTile = null
        afterTile = null
        webTileOpener.cancel()
        if (dashboardLock.tileBeside) startActivity(Intent(this, PhoneShellActivity::class.java).setAction(ACTION_TILE_LEFT))
    }

    private fun onTileGone() {
        val next = afterTile
        afterTile = null
        if (next != null) next() else sideTile = null
    }

    /** A fold or a resize moves the open tile's window. It never restarts the tile. */
    private fun onRightSide(side: Rect?) {
        if (rightSide == side) return
        rightSide = side
        if (sideTile == null || !dashboardLock.tileBeside) return
        startActivity(
            Intent(this, WebTileSideActivity::class.java)
                .putExtra(WebTileSideActivity.EXTRA_SIDE, side?.flattenToString().orEmpty()),
        )
    }

    /** `manage`, or a record opened from the tile beside Home. Taken while the tile is still open, which it isn't for long. */
    internal fun takeTileHandoff(): Boolean {
        if (!dashboardLock.tileBeside) return false
        mainHandler.post {
            webTiles().takeHandoff()?.let(::openJournalAtTileRecord)
            leaveTile()
        }
        return true
    }

    private fun handleIntent(intent: Intent?, cold: Boolean) {
        if (intent == null) return
        if (intent.action == ACTION_TILE_LEFT) return
        if (intent.action == ACTION_TILE_HANDOFF) {
            intent.action = null
            // A replay from history finds the slot already taken, so it does nothing.
            webTiles().takeHandoff()?.let(::openJournalAtTileRecord)
            return
        }
        val rawData = intent.data?.toString()
        if (isTileLink(rawData)) {
            intent.data = null
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
            val tileId = WebTileLink.tileId(rawData) ?: return
            // Resolve first use after the keyed credential check, before asking for an unlock.
            pendingTileId = tileId
            return
        }
        if (rawData != null) {
            if (JournalAuthValidation.isOAuthCallbackUrl(rawData)) {
                // Consume in memory without logging; keep any open journal sheet WebView alive so
                // the in-flight `auth.authorize` Promise resolves directly.
                intent.data = null
                if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
                JournalAuthCallbackBus.deliver(rawData)
                return
            }
            if (app.solstone.observer.phone.garmin.GarminEnvironmentProbe.isGarminActivationLink(rawData)) {
                intent.data = null
                if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
                initialPairingTask = false
                app.solstone.observer.phone.garmin.GarminCourierRuntime.activateAndConnect(applicationContext)
                return
            }
            when (val link = phoneJournalLink(rawData)) {
                PhoneJournalLink.Other -> invalidJournalLink = false
                else -> {
                    // Consume it in memory; neither history replay nor diagnostics need the URI.
                    intent.data = null
                    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
                    initialPairingTask = false
                    val committed = displayedSnapshot() as? PairingGraphSnapshot.Committed
                    val pairingRefused = committed != null && isPairingRefused(committed)
                    val keyedPendingProbe = ::pairingViewModel.isInitialized &&
                        pairingViewModel.approval != null && !keyedProbeDone &&
                        ::stores.isInitialized && stores.publisher.currentSnapshot() is PairingGraphSnapshot.Absent
                    val transition = reducePhoneJournalLinkIntent(
                        current = PhoneJournalLinkPendingState(
                            pendingJournalLinkPath = pendingJournalLinkPath,
                            pendingSocialJoinOpen = pendingSocialJoinOpen,
                            pendingJournalRootOpen = pendingJournalRootOpen,
                            invalidJournalLink = invalidJournalLink,
                        ),
                        link = link,
                        pairingCommitted = committed != null || currentKeyedViewer() != null || confirmedKeyed != null || keyedPendingProbe,
                        pairingRefused = pairingRefused,
                        awaitingMarkConfirmation = isAwaitingMarkConfirmation(),
                    )
                    val invite = transition.saveSocialJoinSpaceRef
                    inviteSaveFailed = invite != null && !heldSocialJoinStore.save(invite)
                    if (inviteSaveFailed) {
                        // A pending open reads the last durable invite. Never replay it for this link.
                        // A previous replacement may already have superseded an active probe.
                        // Disarming that replacement must not revive the old invite.
                        if (pendingSocialJoinOpen && currentInvite() != null) {
                            journalOpen = false
                            keyedViewer = null
                        }
                        pendingSocialJoinOpen = false
                        invalidJournalLink = false
                        return
                    }
                    pendingJournalLinkPath = transition.state.pendingJournalLinkPath
                    pendingSocialJoinOpen = transition.state.pendingSocialJoinOpen
                    pendingJournalRootOpen = transition.state.pendingJournalRootOpen
                    pendingSetupRequest = link !is PhoneJournalLink.Invalid && !pairingRefused
                    invalidJournalLink = transition.state.invalidJournalLink
                    val outcome = if (link is PhoneJournalLink.Invalid) "invalid" else "accepted"
                    PhoneDiagLog.appendRaw("kind=journal_link outcome=$outcome")
                    if (transition.openMark) {
                        pairingViewModel.dispatch(PhonePairingEvent.OpenMark, container.controller, stores)
                    }
                    return
                }
            }
            if (pairingViewModel.approval != null) {
                intent.data = null
                if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
                if (isAwaitingMarkConfirmation()) {
                    pairingViewModel.dispatch(PhonePairingEvent.OpenMark, container.controller, stores)
                } else {
                    pairingViewModel.offerLink(rawData, false, container.controller, stores)
                }
                return
            }
            val step = routePhonePairIntent(pairingViewModel.pairingState, rawData, isAwaitingMarkConfirmation())
            pairingViewModel.applyStep(step, container.controller, stores)
            return
        }
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (isNoticeLaunchAction(intent.action)) {
            acceptNoticeIntent(intent, fromHistory)
            if (fromHistory) return
            val openMarkExtra = intent.getBooleanExtra(EXTRA_OPEN_MARK, false)
            if ((cold || openMarkExtra) && isAwaitingMarkConfirmation()) {
                promptedConfirmationThisProcess = true
                pairingViewModel.dispatch(PhonePairingEvent.OpenMark, container.controller, stores)
            }
            return
        }
        val openMarkExtra = intent.getBooleanExtra(EXTRA_OPEN_MARK, false)
        if ((cold || openMarkExtra) && isAwaitingMarkConfirmation()) {
            promptedConfirmationThisProcess = true
            pairingViewModel.dispatch(PhonePairingEvent.OpenMark, container.controller, stores)
            return
        }
        if (isAwaitingMarkConfirmation() || pairingViewModel.pairingState.session !is PhonePairingSession.Closed) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        if (!cold) {
            if (intent.getBooleanExtra(EXTRA_OPEN_STATUS, false)) {
                closeJournalSheet()
                incomingStatusOpen++
                return
            }
            intent.getStringExtra(EXTRA_PHONE_ROUTE)?.let(::decodePhoneRoute)?.let { route ->
                closeJournalSheet()
                val number = (incomingDetail?.first ?: 0L) + 1L
                incomingDetail = number to route
                routeOverJournal = number
                return
            }
        }
        val committed = displayedSnapshot() as? PairingGraphSnapshot.Committed
        val confirmed = committed != null && confirmedFor(
            JournalConfirmationPolicy.consults,
            stores.journalConfirmationStore,
            committed.home.clientCertFingerprint,
        )
        val refused = committed != null && isPairingRefused(committed)
        val rawOpen = intent.getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN)
        val intentScope = intent.getStringExtra(JournalPushPoster.EXTRA_NOTICE_SCOPE)
        intent.removeExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN)
        intent.removeExtra(JournalPushPoster.EXTRA_NOTICE_SCOPE)
        setIntent(intent)
        if (!confirmed || refused) return
        val path = journalOpenPath(
            freshCreate = true,
            launchedFromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0,
            pairingCommitted = committed != null,
            intentScope = intentScope,
            currentScope = currentNoticeScope(),
            rawPath = rawOpen,
        ) ?: return
        PhoneDiagLog.appendRaw("kind=journal_open")
        journalTarget = JournalSheetTarget.Path(path)
        journalVisitedPath = null
        showJournal()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A held instance keeps the newest link for the instance that replaces it.
        if (ageHeld) return
        handleIntent(intent, cold = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_REGRANT_FOLDER, pendingRegrantFolderId)
        outState.putString(STATE_HELD_FOLDER_PICK, heldFolderPick?.toString())
        if (ageHeld) {
            outState.putBoolean(STATE_AGE_HELD, true)
            return
        }
        outState.putBoolean(STATE_INITIAL_PAIRING_TASK, initialPairingTask)
        savePendingPhotoLocationState(
            outState = outState,
            requestInFlight = photoLocationRequestInFlight,
            pendingAction = pendingPhotoLocationAction,
        )
        outState.putBoolean(STATE_TILE_BESIDE, dashboardLock.tileBeside)
        // Turning, unfolding or resizing the screen keeps this activity (the manifest's
        // configChanges), and so does a change of appearance, so an open journal and its
        // dashboard-lock unlock stay as they were. A language change still rebuilds it, and the
        // journal stays open on the page it was showing. Only then: a journal reopening by itself after the process was gone is
        // not something the owner asked for.
        if (isChangingConfigurations) {
            outState.putString(STATE_PENDING_JOURNAL_LINK, pendingJournalLinkPath)
            outState.putBoolean(STATE_PENDING_SETUP, pendingSetupRequest)
            outState.putString(STATE_PENDING_TILE, pendingTileId)
            outState.putBoolean(STATE_PENDING_SOCIAL_JOIN, pendingSocialJoinOpen)
            outState.putBoolean(STATE_PENDING_JOURNAL_ROOT_OPEN, pendingJournalRootOpen)
            outState.putBoolean(STATE_INVALID_JOURNAL_LINK, invalidJournalLink)
            outState.putBoolean(STATE_INVITE_SAVE_FAILED, inviteSaveFailed)
            if (journalOpen) {
                outState.putBoolean(STATE_JOURNAL_OPEN, true)
                when (val current = journalTarget) {
                    is JournalSheetTarget.SocialJoin -> {
                        outState.putString(STATE_JOURNAL_MODE, JOURNAL_MODE_SOCIAL_JOIN)
                    }
                    is JournalSheetTarget.Normal -> {
                        if (current.heldSpaceRef != null && journalVisitedPath == null) {
                            outState.putString(STATE_JOURNAL_MODE, JOURNAL_MODE_NORMAL_HELD)
                        } else {
                            outState.putString(STATE_JOURNAL_MODE, JOURNAL_MODE_NORMAL)
                            outState.putString(STATE_JOURNAL_PATH, journalVisitedPath)
                        }
                    }
                    is JournalSheetTarget.Path -> {
                        outState.putString(STATE_JOURNAL_MODE, JOURNAL_MODE_PATH)
                        outState.putString(STATE_JOURNAL_PATH, journalVisitedPath ?: current.path)
                    }
                    // Restores through the push-safe path rule: the record's query and fragment may drop
                    // back to the day (accepted).
                    is JournalSheetTarget.TileRecord -> {
                        outState.putString(STATE_JOURNAL_MODE, JOURNAL_MODE_PATH)
                        outState.putString(STATE_JOURNAL_PATH, journalVisitedPath ?: current.path)
                    }
                }
            }
            writeNoticeUiState(
                outState = outState,
                changingConfigurations = true,
                pending = pendingNotice,
                stateId = noticeStateId,
                holdForRetry = noticeHoldForRetry,
            )
        }
    }

    /**
     * Runs [block] every [periodMs] while this screen is started. A backgrounded activity keeps its
     * composition, so a loop launched from it without the lifecycle keeps reading after the owner
     * has left.
     */
    private suspend fun everyWhileStarted(periodMs: Long, block: suspend () -> Unit) {
        lifecycle.everyWhileStarted(periodMs, block)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The app can be stopped while the folder picker is in front, and its next launch can be held.
        pendingRegrantFolderId = savedInstanceState?.getString(STATE_PENDING_REGRANT_FOLDER)
        heldFolderPick = savedInstanceState?.getString(STATE_HELD_FOLDER_PICK)?.let(Uri::parse)
        // ⚠ Before anything below can start capture, pairing or a send. A held instance does nothing
        // else in its whole life, and every lifecycle callback below returns early for it.
        if (AgeSignalGate.holdsLaunch(this) {
                recreatingForAgeClear = true
                (application as? PhoneApplication)?.refreshPendingShortcutGlowClock()
                recreate()
            }
        ) {
            ageHeld = true
            return
        }
        dashboardLock = DashboardDeviceLock(this)
        dashboardLock.onLock = { webTiles().onLock() }
        dashboardLock.onTileGone = ::onTileGone
        (application as PhoneApplication).homeForTiles = this
        dashboardLock.onPolicy = { seconds -> webTiles().notePolicy(seconds) }
        dashboardLock.onPageInput = { webTiles().sheetInput() }
        val restoredPhotoLoc = restorePendingPhotoLocationState(savedInstanceState)
        photoLocationRequestInFlight = restoredPhotoLoc.requestInFlight
        pendingPhotoLocationAction = restoredPhotoLoc.pendingAction
        refreshPhotoLocationState(notifyFoldersOnGrant = false)
        // The held instance's state is not this one's: after the check clears, start cold.
        val restored = savedInstanceState?.takeUnless { it.getBoolean(STATE_AGE_HELD) }
        initialPairingTask = restored?.getBoolean(STATE_INITIAL_PAIRING_TASK, false)
            ?: (isTaskRoot && intent?.action == Intent.ACTION_VIEW && intent?.data != null &&
                !JournalAuthValidation.isOAuthCallbackUrl(intent?.data?.toString()) &&
                !app.solstone.observer.phone.garmin.GarminEnvironmentProbe.isGarminActivationLink(intent?.data?.toString()) &&
                !isTileLink(intent?.data?.toString()) &&
                phoneJournalLink(intent?.data?.toString()) is PhoneJournalLink.Other)
        val app = application as ObserverApplication
        val runtime = ObserverHarnessRuntime.runtime ?: app.runtime.also {
            ObserverHarnessRuntime.runtime = it
        }
        container = runtime.container()
        attachPassiveSourceRuntimes()
        heldFolderPick?.let { picked ->
            heldFolderPick = null
            handOnFolderPick(picked)
        }
        stores = syncStores(applicationContext)
        pairingViewModel = ViewModelProvider(this)[PhonePairingViewModel::class.java]
        hasCameraPermission = hasCamera()

        if (restored == null) {
            handleIntent(intent, cold = true)
        } else {
            pendingNotice = readNoticePending(restored)
            noticeStateId = restored.getString(STATE_NOTICE_STATE_ID)
            noticeHoldForRetry = restored.getBoolean(STATE_NOTICE_HOLD_FOR_RETRY, false)
            pendingJournalLinkPath = restored.getString(STATE_PENDING_JOURNAL_LINK)
            pendingSetupRequest = restored.getBoolean(STATE_PENDING_SETUP)
            pendingTileId = restored.getString(STATE_PENDING_TILE)
            // Rebuilt under an open tile, for a new language or after Android ended it, this app no longer knows the tile.
            if (restored.getBoolean(STATE_TILE_BESIDE)) startActivity(Intent(this, PhoneShellActivity::class.java).setAction(ACTION_TILE_LEFT))
            pendingSocialJoinOpen = restored.getBoolean(STATE_PENDING_SOCIAL_JOIN)
            pendingJournalRootOpen = restored.getBoolean(STATE_PENDING_JOURNAL_ROOT_OPEN)
            invalidJournalLink = restored.getBoolean(STATE_INVALID_JOURNAL_LINK)
            inviteSaveFailed = restored.getBoolean(STATE_INVITE_SAVE_FAILED)
            if (restored.getBoolean(STATE_JOURNAL_OPEN)) {
                when (restored.getString(STATE_JOURNAL_MODE)) {
                    JOURNAL_MODE_SOCIAL_JOIN -> {
                        val held = heldSocialJoinStore.read()
                        if (held != null) {
                            journalTarget = JournalSheetTarget.SocialJoin(held)
                            journalOpen = true
                        }
                    }
                    JOURNAL_MODE_NORMAL_HELD -> {
                        journalTarget = JournalSheetTarget.Normal(heldSpaceRef = heldSocialJoinStore.read())
                        journalOpen = true
                    }
                    else -> {
                        val savedPath = restored.getString(STATE_JOURNAL_PATH)
                        journalTarget = if (savedPath != null) {
                            JournalSheetTarget.Path(savedPath)
                        } else {
                            JournalSheetTarget.Normal()
                        }
                        journalOpen = true
                    }
                }
            }
        }

        pushFactsExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "phone-push-facts").apply { isDaemon = true }
        }
        pushDeliveryUnsubscribe = stores.addPushDeliveryStateListener { nextState ->
            pushFactsExecutor?.execute {
                refreshJournalPush(nextState, repair = false)
            }
        }

        val capture = captureSurfaceFromIntent()
        val decoratedSources = AudioOffNoticeDecoratedSourcesReader(
            delegate = container.sources,
            readNotice = { intake.audioOffNotices.read() },
        )
        val phoneApp = application as PhoneApplication
        val baseReadStatus = PhoneStatusSupplier.forContainer(container)
        val factory = PhoneShellViewModelFactory(
            sources = decoratedSources,
            readStatus = {
                baseReadStatus().also { backlog ->
                    phoneApp.notifyJournalConnectivity(statusOnline = backlog.isStatusOnline())
                }
            },
            asyncLoad = container.asyncLoad,
            awaitingMarkConfirmation = { phoneAwaitingMarkConfirmation(this@PhoneShellActivity) },
            recoveryCompleted = { container.recoveryCompleted },
            audioAwaitingCustody = { phoneAudioAwaitingCustody(this@PhoneShellActivity, container) },
            gapStatus = { phoneGapStatus(this@PhoneShellActivity) },
            unknownJournals = DialDiagnostics.sightings::current,
            capturedStatusState = capture.capturedStatusState,
        )
        sourcesViewModel = ViewModelProvider(
            this,
            factory,
        ).get(SourcesViewModel::class.java)
        statusViewModel = ViewModelProvider(this, factory).get(PhoneStatusViewModel::class.java)
        statusHost = PhoneStatusHost(statusViewModel)
        val listener: (ImportUploadProgressEvent) -> Unit = { event ->
            val nowMs = System.currentTimeMillis()
            val phaseChanged = lastImportProgressPhase.getAndSet(event.phase) != event.phase
            if (phaseChanged || (nowMs - lastImportProgressRefreshMs.get()) >= 250L) {
                lastImportProgressRefreshMs.set(nowMs)
                refreshImports()
            }
        }
        importProgressListener = listener
        ImportCustodyStore.addProgressListener(listener)
        readNoticePosture()
        setContent {
            var screenVisibility by remember { mutableStateOf(PhoneScreenVisibility.Hidden) }
            val pollImports = screenVisibility.shouldPollImports()
            val pollIntake = screenVisibility.shouldPollIntake()
            val pollWatch = screenVisibility.shouldPollWatch()
            LaunchedEffect(pollImports) {
                if (pollImports) {
                    everyWhileStarted(2_000) {
                        importPollTicksForTest.incrementAndGet()
                        refreshImports()
                    }
                }
            }
            LaunchedEffect(pollIntake) {
                if (pollIntake) {
                    everyWhileStarted(2_000) {
                        intakePollTicksForTest.incrementAndGet()
                        refreshIntake()
                    }
                }
            }
            var watchPage by remember { mutableStateOf<WatchSourcePageModel?>(null) }
            var watchReloadTrigger by remember { mutableStateOf(0) }
            val onUpdateSolstoneApp = remember {
                val appContext = applicationContext
                { GarminWatchPage.openStore(appContext, appContext.packageName) }
            }
            val onUpdatePlayServices = remember {
                val appContext = applicationContext
                { GarminWatchPage.openStore(appContext, "com.google.android.gms") }
            }
            val onWatchRetry = remember<() -> Unit> {
                {
                    playServicesAvailabilityCache.invalidate()
                    watchReloadTrigger++
                }
            }
            LaunchedEffect(pollWatch, watchReloadTrigger) {
                if (!pollWatch) return@LaunchedEffect
                everyWhileStarted(2_000) {
                    watchPollTicksForTest.incrementAndGet()
                    val prior = watchPage
                    watchPage = withContext(Dispatchers.IO) {
                        val contact = runCatching { PhoneWatchContactStore(this@PhoneShellActivity).read() }.getOrNull()
                        runCatching {
                            val dao = container.persistenceDatabase().watchSourceDao()
                            val first = dao.firstReceiptEpochMs()
                            pollWatchSourcePage(
                                contact = contact,
                                firstReceiptEpochMs = first,
                                storageLow = { filesDir.usableSpace < WatchCourierProtocol.STORAGE_FLOOR_BYTES },
                                heldOnPhone = { dao.heldOnPhone(stores.segmentDestination(applicationContext, loadOffline = true).instanceId) },
                                playServicesAvailable = playServicesAvailabilityCache::get,
                                nowMs = System.currentTimeMillis(),
                                buildGarmin = { garminContact, firstReceipt, held, low, now ->
                                    GarminWatchPage.build(
                                        context = this@PhoneShellActivity,
                                        contact = garminContact,
                                        firstReceiptEpochMs = firstReceipt,
                                        heldOnPhone = held,
                                        storageLow = low,
                                        nowMs = now,
                                    )
                                },
                                onUpdateSolstoneApp = onUpdateSolstoneApp,
                                onUpdatePlayServices = onUpdatePlayServices,
                            )
                        }.getOrElse {
                            buildWatchReadErrorFallback(
                                contact = contact,
                                priorPage = prior,
                                onRetry = onWatchRetry,
                            )
                        }
                    }
                }
            }
            val approval = pairingViewModel.approval
            val journal = if (approval != null) stores.keyedJournal() else null
            val browserHost = PhoneJournalTestHooks.keyedBrowserHostOverride
                ?: remember(journal, approval, stores) {
                    if (approval != null && journal != null) LiveKeyedJournalBrowserHost(journal, approval, stores) else null
                }
            val keyedSnapshot = browserHost?.collectSnapshot()
            val live = journal?.observed?.collectAsState()?.value
            val keyedCleared = keyedSnapshot?.cleared ?: 0L
            val keyedSessionEpoch = keyedSnapshot?.sessionEpoch ?: 0L
            val admitted = live as? KeyedJournal.Admission
            val admittedInfo = keyedSnapshot?.admittedInfo
            val admittedPairing = admittedInfo?.pairing
            val activeKeyedViewer = keyedSnapshot?.liveViewer
            val statusState = statusViewModel.statusState
            val snapshot = (statusState as? LoadState.Loaded)?.value
            var pairingSnapshot by remember { mutableStateOf(displayedSnapshot()) }
            val destination = segmentDestination(pairingSnapshot, live, confirmedKeyed?.pairing?.instanceId)
            LaunchedEffect(destination) {
                if (heldSegmentsRequested) refreshHeldFailedSegments()
            }
            var journalConfirmed by remember {
                val snapshot = displayedSnapshot()
                mutableStateOf(
                    snapshot is PairingGraphSnapshot.Committed && confirmedFor(
                        JournalConfirmationPolicy.consults,
                        stores.journalConfirmationStore,
                        snapshot.home.clientCertFingerprint,
                    )
                )
            }
            var markPresentation by remember {
                mutableStateOf(stores.journalIdentityCoordinator.currentPresentation())
            }
            var markGeneration by remember {
                mutableStateOf(stores.journalIdentityCoordinator.currentPresentationGeneration())
            }
            var wishStoreState by remember { mutableStateOf(intake.readWishStoreState()) }
            LaunchedEffect(wishStoreRefreshEpoch) {
                if (wishStoreRefreshEpoch > 0L) {
                    wishStoreState = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        intake.readWishStoreState()
                    }
                }
            }
            val hapticsStore = remember { getSharedPreferences("phone-shell", MODE_PRIVATE) }
            val problemReportStore = remember {
                PhoneProblemReportStore(filesDir.resolve("problem-reports"))
            }
            var problemReports by remember { mutableStateOf(problemReportStore.list()) }
            val shellScope = rememberCoroutineScope()
            var journalMutationFailed by remember { mutableStateOf(false) }
            var journalMutationFromThisDevice by remember { mutableStateOf(false) }
            var migrationRecord by remember { mutableStateOf<PairingMigrationRecord?>(null) }
            var migrationListing by remember { mutableStateOf<PairingMigrationListing?>(null) }
            var migrationSelected by remember { mutableStateOf<MigrationClient?>(null) }
            var migrationDialogOpen by remember { mutableStateOf(false) }
            var migrationBusy by remember { mutableStateOf(false) }
            var migrationSurface by remember { mutableStateOf(MigrationSurface.OFFER) }
            var migrationStoreUnavailable by remember { mutableStateOf(false) }
            var migrationInventorySettled by remember { mutableStateOf(false) }
            var technicalDetailsRequest by remember { mutableStateOf(0L) }
            val migrationOwner = stores.pairingMigrationOwner

            fun publishMigration(result: PairingMigrationResult) {
                migrationStoreUnavailable = false
                when (result) {
                    PairingMigrationResult.NoOffer -> {
                        migrationRecord = null
                        migrationListing = null
                        migrationSelected = null
                    }
                    is PairingMigrationResult.Offer -> {
                        migrationRecord = result.record
                        migrationSurface = when {
                            result.record.refusalReason == TARGET_UNAVAILABLE_REASON -> MigrationSurface.TARGET_UNAVAILABLE
                            result.record.stage == PairingMigrationStage.AWAITING_SELECTION -> MigrationSurface.CONFIRM
                            result.record.stage == PairingMigrationStage.TERMINAL_REFUSED &&
                                result.record.refusalReason == "migration_protocol_unsupported" -> MigrationSurface.UNSUPPORTED
                            result.record.stage == PairingMigrationStage.TERMINAL_REFUSED -> MigrationSurface.REFUSED
                            else -> MigrationSurface.OFFER
                        }
                        if (result.record.stage in setOf(
                                PairingMigrationStage.TERMINAL_KEEP_BOTH,
                                PairingMigrationStage.TERMINAL_REPLACED,
                                PairingMigrationStage.SKIPPED_NO_OTHER_CLIENT,
                            )
                        ) migrationDialogOpen = false
                    }
                    is PairingMigrationResult.Listing -> {
                        migrationListing = result.value
                        migrationSelected = null
                        migrationRecord = migrationRecord?.copy(
                            stage = PairingMigrationStage.LISTING,
                            requestSequence = result.value.requestSequence,
                            selectedCid = null,
                            refusalReason = null,
                        )
                        migrationSurface = if (result.value.clients.isEmpty()) {
                            MigrationSurface.PICKER_EMPTY
                        } else {
                            MigrationSurface.PICKER
                        }
                    }
                    is PairingMigrationResult.Pending -> {
                        migrationRecord = result.record
                        migrationSurface = when (result.reason) {
                            PairingMigrationPendingReason.DECISION_UNKNOWN -> MigrationSurface.CHECKING
                            PairingMigrationPendingReason.LIST_OFFLINE -> MigrationSurface.OFFLINE
                            PairingMigrationPendingReason.LIST_UNAVAILABLE -> MigrationSurface.LIST_UNAVAILABLE
                            PairingMigrationPendingReason.SAVED_CONNECTION_REFUSED -> MigrationSurface.KEY_REFUSED
                        }
                    }
                    is PairingMigrationResult.Terminal -> {
                        migrationRecord = result.record
                        if (result.record.stage == PairingMigrationStage.TERMINAL_REFUSED) {
                            migrationSurface = if (result.record.refusalReason == "migration_protocol_unsupported") {
                                MigrationSurface.UNSUPPORTED
                            } else {
                                MigrationSurface.REFUSED
                            }
                        } else {
                            migrationDialogOpen = false
                        }
                    }
                    PairingMigrationResult.StaleGeneration -> {
                        migrationRecord = null
                        migrationListing = null
                        migrationSelected = null
                        migrationDialogOpen = false
                    }
                    PairingMigrationResult.Unavailable -> {
                        migrationStoreUnavailable = true
                        migrationSurface = MigrationSurface.STORAGE
                    }
                    PairingMigrationResult.InvalidSelection -> {
                        migrationListing = null
                        migrationSelected = null
                        migrationSurface = MigrationSurface.OFFER
                    }
                    PairingMigrationResult.ConfirmationRequired -> {
                        migrationSelected = null
                        migrationSurface = MigrationSurface.OFFER
                    }
                }
            }

            fun performMigration(
                progress: MigrationSurface,
                action: (PairingMigrationOwner) -> PairingMigrationResult,
            ) {
                val owner = migrationOwner ?: run {
                    migrationStoreUnavailable = true
                    migrationSurface = MigrationSurface.STORAGE
                    return
                }
                migrationSurface = progress
                migrationBusy = true
                shellScope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { action(owner) }.getOrElse { PairingMigrationResult.Unavailable } }
                    migrationBusy = false
                    publishMigration(result)
                }
            }

            fun deferMigration() {
                val expected = migrationRecord?.generation ?: (pairingSnapshot as? PairingGraphSnapshot.Committed)?.pairing
                migrationDialogOpen = false
                migrationSelected = null
                if (expected != null) performMigration(MigrationSurface.OFFER) { it.defer(expected) }
            }

            fun openDeviceChoice() {
                migrationSelected = null
                val owner = migrationOwner
                if (owner == null) {
                    migrationDialogOpen = true
                    publishMigration(PairingMigrationResult.Unavailable)
                    return
                }
                migrationBusy = true
                val started = owner.currentPairing()
                shellScope.launch {
                    var current = withContext(Dispatchers.IO) {
                        runCatching { owner.currentOffer() }.getOrElse { PairingMigrationResult.Unavailable }
                    }
                    if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                        migrationBusy = false
                        return@launch
                    }
                    val unseen = (current as? PairingMigrationResult.Offer)?.record
                    if (unseen?.stage == PairingMigrationStage.OFFER_NOT_SHOWN) {
                        if (journalConfirmed) {
                            val decision = withContext(Dispatchers.IO) {
                                runCatching { owner.decideInitialClients(unseen.generation) }
                                    .getOrElse { InitialClientDecision.PreflightFailed }
                            }
                            if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                                migrationBusy = false
                                return@launch
                            }
                            when (val plan = planPhoneFreshPair(journalConfirmed = true, decision)) {
                                PhoneFreshPairPlan.DoNothing,
                                PhoneFreshPairPlan.Drop -> {
                                    migrationBusy = false
                                    return@launch
                                }
                                is PhoneFreshPairPlan.ApplySkip -> {
                                    migrationBusy = false
                                    migrationDialogOpen = false
                                    migrationInventorySettled = true
                                    publishMigration(PairingMigrationResult.Offer(plan.record))
                                    return@launch
                                }
                                PhoneFreshPairPlan.ClaimAndShow -> {
                                    val claimed = withContext(Dispatchers.IO) {
                                        runCatching { owner.claimInitialPresentation(unseen.generation) }.getOrElse { false }
                                    }
                                    if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                                        migrationBusy = false
                                        return@launch
                                    }
                                    current = withContext(Dispatchers.IO) {
                                        runCatching { owner.currentOffer() }.getOrElse { PairingMigrationResult.Unavailable }
                                    }
                                    if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                                        migrationBusy = false
                                        return@launch
                                    }
                                    migrationBusy = false
                                    migrationInventorySettled = true
                                    publishMigration(current)
                                    if (claimed) migrationDialogOpen = true
                                    return@launch
                                }
                                is PhoneFreshPairPlan.FollowExisting -> {
                                    current = plan.result
                                }
                            }
                        } else {
                            withContext(Dispatchers.IO) { owner.claimInitialPresentation(unseen.generation) }
                            if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                                migrationBusy = false
                                return@launch
                            }
                            current = withContext(Dispatchers.IO) {
                                runCatching { owner.currentOffer() }.getOrElse { PairingMigrationResult.Unavailable }
                            }
                            if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                                migrationBusy = false
                                return@launch
                            }
                            val stillUnseen = (current as? PairingMigrationResult.Offer)?.record?.stage ==
                                PairingMigrationStage.OFFER_NOT_SHOWN
                            if (stillUnseen) current = PairingMigrationResult.Unavailable
                        }
                    }
                    val record = (current as? PairingMigrationResult.Offer)?.record
                    when (phoneDeviceChoiceRecoveryAction(record?.stage)) {
                        PhoneDeviceChoiceRecoveryAction.HIDE -> {
                            migrationBusy = false
                            migrationDialogOpen = false
                            migrationInventorySettled = true
                            publishMigration(current)
                        }
                        PhoneDeviceChoiceRecoveryAction.REFRESH_CLIENTS -> {
                            val awaitingSelection = checkNotNull(record)
                            migrationDialogOpen = true
                            migrationListing = null
                            migrationSelected = null
                            migrationSurface = MigrationSurface.PREPARING
                            val refreshed = withContext(Dispatchers.IO) {
                                runCatching { owner.listClients(awaitingSelection.generation) }
                                    .getOrElse { PairingMigrationResult.Unavailable }
                            }
                            if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                                migrationBusy = false
                                return@launch
                            }
                            migrationBusy = false
                            publishMigration(refreshed)
                        }
                        PhoneDeviceChoiceRecoveryAction.RESUME_DECISION -> {
                            val decision = checkNotNull(record)
                            migrationDialogOpen = true
                            migrationSurface = MigrationSurface.CHECKING
                            val resumed = withContext(Dispatchers.IO) {
                                runCatching { owner.resume(decision.generation) }.getOrElse { PairingMigrationResult.Unavailable }
                            }
                            if (!freshPairResultIsCurrent(started, owner.currentPairing())) {
                                migrationBusy = false
                                return@launch
                            }
                            migrationBusy = false
                            publishMigration(resumed)
                        }
                        PhoneDeviceChoiceRecoveryAction.SHOW_CURRENT -> {
                            migrationBusy = false
                            migrationDialogOpen = current !is PairingMigrationResult.NoOffer
                            publishMigration(current)
                        }
                    }
                }
            }
            // One routine, two entry points. The pane that was pressed is what decides which
            // pane's failure note the owner is shown.
            val mayForget = snapshot?.status?.waitingForApproval() != null &&
                (!dashboardLock.enabled || dashboardLock.available) && !AgeSignalGate.closed()
            fun removalAllowed() = !AgeSignalGate.closed() &&
                (statusViewModel.statusState as? LoadState.Loaded)?.value?.status?.waitingForApproval() != null
            val unpairFrom: (Boolean) -> Unit = unpair@{ fromThisDevice ->
                if (admitted != null) {
                    if (mayForget) dashboardLock.confirmRemoval(
                        { removalAllowed() && journal.observed.value === admitted && approval?.panel == null },
                        { approval?.forget(stores, admitted) },
                    )
                    return@unpair
                }
                val offline = confirmedKeyed
                if (offline != null && approval != null) {
                    if (mayForget) dashboardLock.confirmRemoval(
                        { removalAllowed() && confirmedKeyed == offline && approval.panel == null &&
                            journal?.observed?.value === KeyedJournal.Empty },
                        { approval.forgetOffline(stores, offline) },
                    )
                    return@unpair
                }
                if (journal != null && (journal.observed.value !== KeyedJournal.Empty ||
                    stores.publisher.currentSnapshot() !is PairingGraphSnapshot.Committed)) {
                    journalMutationFromThisDevice = fromThisDevice
                    journalMutationFailed = true
                    return@unpair
                }
                journalMutationFailed = false
                journalMutationFromThisDevice = fromThisDevice
                PhoneDiagLog.appendRaw("kind=unpair")
                shellScope.launch {
                    // 🔴 The journal half runs FIRST and on its own thread: it authenticates with
                    // the very credential `forget()` is about to delete. It never blocks the local
                    // half. The owner is not told when the journal cannot be reached.
                    val cleared = leaveJournal(
                        dispatcher = Dispatchers.IO,
                        revoke = { revokeThisDeviceOnJournal(stores.publisher) },
                        forget = stores.publisher::forget,
                        log = PhoneDiagLog::appendRaw,
                    ) is GraphMutationResult.Cleared
                    if (cleared) {
                        resetNoticeTestState(clearSupportedScope = true)
                        clearPendingNotice()
                        forgetPushAfterCleared(stores)
                        statusViewModel.refresh()
                    } else {
                        journalMutationFailed = true
                    }
                }
            }
            var installPickerOpen by remember { mutableStateOf(false) }
            var hapticsEnabled by remember {
                mutableStateOf(hapticsStore.getBoolean("haptics-enabled", true))
            }
            DisposableEffect(stores) {
                val pairingSubscription = stores.publisher.subscribe { next ->
                    mainHandler.post {
                        statusViewModel.refresh()
                        val effective = displayedSnapshot()
                        val before = pairingSnapshot
                        pairingSnapshot = effective
                        if (pairingDiagKey(before) != pairingDiagKey(effective)) {
                            PhoneDiagLog.appendRaw("kind=pairing state=${pairingDiagState(effective)}")
                        }
                        pairingViewModel.closeQuestionIfNothingToAnswer(isAwaitingMarkConfirmation(), container.controller, stores)
                    }
                }
                val removeMarkListener = stores.journalIdentityCoordinator.addGenerationListener { generation, next ->
                    mainHandler.post {
                        val current = (stores.publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)
                            ?.pairing
                        if (generation == null || generation == current) {
                            markGeneration = generation
                            markPresentation = next
                        }
                    }
                }
                val removeConfirmationListener = stores.journalConfirmationStore.addListener {
                    mainHandler.post {
                        statusViewModel.refresh()
                        val snapshot = displayedSnapshot()
                        journalConfirmed = snapshot is PairingGraphSnapshot.Committed && confirmedFor(
                            JournalConfirmationPolicy.consults,
                            stores.journalConfirmationStore,
                            snapshot.home.clientCertFingerprint,
                        )
                    }
                }
                val removeSightingListener = DialDiagnostics.sightings.addListener {
                    mainHandler.post { statusViewModel.onUnknownJournalsChanged() }
                }
                onDispose {
                    pairingSubscription.cancel()
                    removeMarkListener()
                    removeConfirmationListener()
                    removeSightingListener()
                }
            }
            LaunchedEffect(
                pairingSnapshot.sequenceNumber,
                (pairingSnapshot as? PairingGraphSnapshot.Committed)?.home?.state,
                journalConfirmed,
                migrationRefreshEpoch,
            ) {
                val snapshot = pairingSnapshot
                journalConfirmed = snapshot is PairingGraphSnapshot.Committed && confirmedFor(
                    JournalConfirmationPolicy.consults,
                    stores.journalConfirmationStore,
                    snapshot.home.clientCertFingerprint,
                )
                if (snapshot is PairingGraphSnapshot.Committed && snapshot.home.state == IdentityState.REVOKED && journalOpen) {
                    if (pairingViewModel.pairingState.session !is PhonePairingSession.Closed) {
                        journalOpen = false
                        clearPendingNotice()
                    } else {
                        openPairingRepairFromJournalSheet()
                    }
                }
                val fresh = snapshot as? PairingGraphSnapshot.Committed
                val owner = migrationOwner
                if (fresh == null || !journalConfirmed || owner == null) {
                    migrationRecord = null
                    migrationListing = null
                    migrationSelected = null
                    migrationStoreUnavailable = false
                    migrationInventorySettled = false
                } else {
                    val started = owner.currentPairing()
                    val offered = withContext(Dispatchers.IO) {
                        runCatching { owner.currentOffer() }.getOrElse { PairingMigrationResult.Unavailable }
                    }
                    if (!freshPairResultIsCurrent(started, owner.currentPairing())) return@LaunchedEffect
                    val record = (offered as? PairingMigrationResult.Offer)?.record
                    if (record?.stage == PairingMigrationStage.OFFER_NOT_SHOWN) {
                        migrationInventorySettled = false
                        migrationDialogOpen = false
                        val decision = withContext(Dispatchers.IO) {
                            runCatching { owner.decideInitialClients(record.generation) }
                                .getOrElse { InitialClientDecision.PreflightFailed }
                        }
                        if (!freshPairResultIsCurrent(started, owner.currentPairing())) return@LaunchedEffect
                        when (val plan = planPhoneFreshPair(journalConfirmed = true, decision)) {
                            PhoneFreshPairPlan.DoNothing,
                            PhoneFreshPairPlan.Drop -> return@LaunchedEffect
                            is PhoneFreshPairPlan.ApplySkip -> {
                                publishMigration(PairingMigrationResult.Offer(plan.record))
                                migrationDialogOpen = false
                                migrationInventorySettled = true
                            }
                            PhoneFreshPairPlan.ClaimAndShow -> {
                                val claimed = withContext(Dispatchers.IO) {
                                    runCatching { owner.claimInitialPresentation(record.generation) }.getOrElse { false }
                                }
                                if (!freshPairResultIsCurrent(started, owner.currentPairing())) return@LaunchedEffect
                                val shown = withContext(Dispatchers.IO) {
                                    runCatching { owner.currentOffer() }.getOrElse { PairingMigrationResult.Unavailable }
                                }
                                if (!freshPairResultIsCurrent(started, owner.currentPairing())) return@LaunchedEffect
                                publishMigration(shown)
                                if (claimed) {
                                    migrationDialogOpen = true
                                }
                                migrationInventorySettled = true
                            }
                            is PhoneFreshPairPlan.FollowExisting -> {
                                publishMigration(plan.result)
                                val currentRec = (plan.result as? PairingMigrationResult.Offer)?.record
                                if (currentRec?.stage == PairingMigrationStage.READY_TO_SUBMIT ||
                                    currentRec?.stage == PairingMigrationStage.SUBMITTED_UNKNOWN
                                ) {
                                    val resumed = withContext(Dispatchers.IO) {
                                        runCatching { owner.resume(currentRec.generation) }.getOrElse { PairingMigrationResult.Unavailable }
                                    }
                                    if (!freshPairResultIsCurrent(started, owner.currentPairing())) return@LaunchedEffect
                                    publishMigration(resumed)
                                }
                                migrationInventorySettled = true
                            }
                        }
                    } else {
                        publishMigration(offered)
                        if (record?.stage == PairingMigrationStage.READY_TO_SUBMIT ||
                            record?.stage == PairingMigrationStage.SUBMITTED_UNKNOWN
                        ) {
                            val resumed = withContext(Dispatchers.IO) {
                                runCatching { owner.resume(record.generation) }.getOrElse { PairingMigrationResult.Unavailable }
                            }
                            if (!freshPairResultIsCurrent(started, owner.currentPairing())) return@LaunchedEffect
                            publishMigration(resumed)
                        }
                        migrationInventorySettled = true
                    }
                }
            }
            val panel = approval?.panel
            // A missing confirmed pairing can also mean approval, removal or inaccessible storage.
            // Never reuse a prior generation's vacancy during a replacement or reset.
            var emptyKeyedSlot by remember(live, keyedSnapshot, panel, keyedCleared, keyedSessionEpoch, pairingSnapshot.sequenceNumber) {
                mutableStateOf<Boolean?>(if (browserHost == null) true else null)
            }
            LaunchedEffect(live, keyedSnapshot, panel, keyedCleared, keyedSessionEpoch, pairingSnapshot.sequenceNumber) {
                keyedProbeDone = false
                keyedVacant = false
                val (confirmed, vacant) = withContext(Dispatchers.IO) {
                    val saved = if (browserHost != null && admittedInfo == null && pairingSnapshot !is PairingGraphSnapshot.Committed) {
                        browserHost.confirmedPairing()
                    } else null
                    saved to (browserHost != null && browserHost.vacant())
                }
                confirmedKeyed = confirmed
                keyedVacant = vacant
                emptyKeyedSlot = browserHost == null || vacant
                keyedProbeDone = true
            }
            var versionUpdates by remember { mutableStateOf(0L) }
            androidx.compose.runtime.DisposableEffect(stores.journalVersionCoordinator) {
                val remove = stores.journalVersionCoordinator.addListener { mainHandler.post { versionUpdates++ } }
                onDispose { remove() }
            }
            val keyedInfo = admittedInfo?.let { it.pairing to it.caFingerprint }
                ?: confirmedKeyed?.let { it.pairing to it.caFingerprint }
            var keyedVersionReading by remember { mutableStateOf<JournalVersionReading?>(null) }
            LaunchedEffect(keyedInfo, versionUpdates, live) {
                keyedVersionReading = if (keyedInfo != null) {
                    withContext(Dispatchers.IO) {
                        stores.journalVersionCoordinator.currentReading(keyedInfo.first.instanceId, keyedInfo.second)
                    }
                } else {
                    null
                }
            }
            val currentPairing = (pairingSnapshot as? PairingGraphSnapshot.Committed)?.pairing
            val currentMarkPresentation = if (keyedInfo != null) {
                remember(keyedInfo.first) {
                    runCatching { JournalMarkPresentation.Identified(journalMarkFromJid(keyedInfo.first.instanceId)) }
                        .getOrDefault(JournalMarkPresentation.Unavailable)
                }
            } else shellMarkPresentation(
                currentPairing = currentPairing,
                markGeneration = markGeneration,
                journalConfirmed = journalConfirmed,
                markPresentation = markPresentation,
            )
            val journalFacts = phoneJournalFacts(
                pairing = pairingSnapshot,
                status = snapshot?.status,
                intakeRunning = ObserverForegroundService.heldCaptureForegroundTypes != null,
                check = connectionCheck,
            ).let { facts ->
                when {
                    admittedInfo != null -> facts.copy(
                        fingerprint = admittedInfo.caFingerprint,
                        location = phoneText("android.phone.source.route.fixed", "route" to keyedRouteKey(admittedInfo.isRelay, admittedInfo.relayOrigin)),
                        connection = phoneText("android.source.connected"),
                        version = journalVersionDisplayText(keyedVersionReading),
                    )
                    confirmedKeyed != null -> facts.copy(
                        fingerprint = confirmedKeyed!!.caFingerprint,
                        location = phoneText("android.phone.source.route.fixed", "route" to keyedRouteKey(confirmedKeyed!!.isRelay, confirmedKeyed!!.relayOrigin)),
                        connection = phoneText("android.source.offline"),
                        version = journalVersionDisplayText(keyedVersionReading),
                    )
                    else -> facts
                }
            }
            val loadEventLog: suspend () -> String = remember {
                {
                    withContext(Dispatchers.IO) {
                        when (val log = PhoneDiagLog.installedSink()?.readResult()) {
                            is DiagnosticLogRead.Complete -> log.content
                            is DiagnosticLogRead.Partial -> phoneText("android.phone.some.events.couldn.t.be") + "\n" + log.content
                            DiagnosticLogRead.Unreadable -> phoneText("android.phone.event.log.couldn.t.be")
                            null -> phoneText("android.phone.event.log.couldn.t.be")
                        }
                    }
                }
            }
            val offlineKeyedPairing = confirmedKeyed?.pairing
            val activeKeyedPairing = when {
                admittedPairing != null -> admittedPairing
                keyedSnapshot?.removed == true -> null
                offlineKeyedPairing != null -> offlineKeyedPairing
                keyedSnapshot?.emptyOrUnavailable == true -> browserHost?.peekConfirmedPairing()?.pairing
                else -> null
            }
            val awaitsKeyed = admittedPairing == null && activeKeyedPairing != null && !AgeSignalGate.closed()
            // Beside Home the journal stays open offline and keeps looking; on one side an already-open
            // keyed page also stays open across a drop and keeps looking until it reconnects or closes.
            val restsOffline = awaitsKeyed && journalResting != null
            val looksForKeyed = awaitsKeyed && (journalResting != null || journalOpen)
            LaunchedEffect(looksForKeyed) {
                if (looksForKeyed) lifecycle.lookForTheJournalAgain { browserHost?.reconnectIfConfirmed() }
            }
            val wasAdmitted = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
            if (approval != null && journal != null) {
                LaunchedEffect(live) {
                    when (live) {
                        is KeyedJournal.Admission -> wasAdmitted.set(true)
                        KeyedJournal.Empty -> if (wasAdmitted.getAndSet(false)) {
                            withContext(Dispatchers.IO) { stores.journalVersionCoordinator.onConnectionLost() }
                        }
                        is KeyedJournal.Removed -> {
                            wasAdmitted.set(false)
                            withContext(Dispatchers.IO) { stores.journalVersionCoordinator.onIdentityChanged() }
                        }
                        else -> Unit
                    }
                    refreshImports()
                    if (::statusViewModel.isInitialized) statusViewModel.refresh()
                    (application as PhoneApplication).notifyKeyedConnectivityChanged()
                    if (live == null || live !== journal.observed.value) return@LaunchedEffect
                    approval.observe(live)
                    if (admitted != null) {
                        if (withContext(Dispatchers.IO) { admitted.current() } &&
                            journal.observed.value === admitted && !AgeSignalGate.closed()) {
                            SyncScheduler.enqueueFollowUp(applicationContext, phoneSpec.stream)
                        }
                    }
                }
                LaunchedEffect(admitted) {
                    if (admitted != null) {
                        runKeyedAdmissionLivenessLoop(
                            lifecycle = lifecycle,
                            check = { admitted.current() },
                        )
                    }
                }
                LaunchedEffect(approval) {
                    val returning = intent?.getBooleanExtra(EXTRA_RETURN_FROM_PAIRING, false) == true
                    intent?.removeExtra(EXTRA_RETURN_FROM_PAIRING)
                    approval.onLaunch(
                        stores,
                        automatic = !returning && pairingViewModel.pairingState.session is PhonePairingSession.Closed,
                    )
                }
            }
            val pairingOpen = panel != null || pairingViewModel.pairingState.session !is PhonePairingSession.Closed
            LaunchedEffect(pairingOpen, pairingViewModel.pairingState.session, pairingViewModel.inFlightPairAttempts,
                pairingSnapshot, journalConfirmed) {
                if (initialPairingTask && !pairingOpen && pairingViewModel.inFlightPairAttempts == 0 &&
                    !isAwaitingMarkConfirmation()) {
                    consumeInitialPairingTask()
                }
            }
            val journalRefused = (pairingSnapshot as? PairingGraphSnapshot.Committed)?.let { committed ->
                isPairingRefused(committed)
            } ?: false
            val noJournal = pairingSnapshot is PairingGraphSnapshot.Absent &&
                admittedInfo == null && confirmedKeyed == null && emptyKeyedSlot == true &&
                approval?.approvalPending != true && approval?.waitingForMark != true
            fun showSetup() {
                incomingDetail = ((incomingDetail?.first ?: 0L) + 1L) to PhoneRoute.YourJournal
            }
            LaunchedEffect(pendingSetupRequest, pendingTileId, noJournal, pairingOpen, emptyKeyedSlot, pairingSnapshot) {
                if (pairingOpen || AgeSignalGate.closed() || emptyKeyedSlot == null) return@LaunchedEffect
                val tile = pendingTileId
                if (noJournal && (pendingSetupRequest || tile != null)) {
                    showSetup()
                } else if (tile != null && !isDestroyed) {
                    openTile(WebTileEntry.LINK, tile)
                }
                pendingSetupRequest = false
                pendingTileId = null
            }
            LaunchedEffect(
                pendingJournalLinkPath,
                pendingSocialJoinOpen,
                pendingJournalRootOpen,
                pairingSnapshot,
                journalConfirmed,
                pairingOpen,
                journalRefused,
                admittedInfo,
                activeKeyedViewer,
                confirmedKeyed,
                keyedProbeDone,
            ) {
                if (browserHost != null && !keyedProbeDone && admittedInfo == null &&
                    pairingSnapshot !is PairingGraphSnapshot.Committed
                ) {
                    return@LaunchedEffect
                }
                val hasKeyed = admittedInfo != null || confirmedKeyed != null
                val pairingCommitted = pairingSnapshot is PairingGraphSnapshot.Committed || hasKeyed
                val confirmed = if (hasKeyed) activeKeyedViewer != null && !AgeSignalGate.closed() else journalConfirmed
                when (
                    decidePhoneJournalRootEffect(
                        pendingJournalRootOpen = pendingJournalRootOpen,
                        pairingCommitted = pairingCommitted,
                        journalRefused = journalRefused,
                        pairingOpen = pairingOpen,
                        journalConfirmed = confirmed,
                        journalOpen = journalOpen,
                        showingSocialJoin = journalTarget is JournalSheetTarget.SocialJoin,
                    )
                ) {
                    PhoneJournalRootEffectAction.CLEAR_ONLY -> {
                        pendingJournalRootOpen = false
                    }
                    PhoneJournalRootEffectAction.OPEN_NORMAL -> {
                        pendingJournalRootOpen = false
                        keyedViewer = activeKeyedViewer
                        journalTarget = JournalSheetTarget.Normal(heldSpaceRef = heldSocialJoinStore.read())
                        journalVisitedPath = null
                        showJournal()
                        return@LaunchedEffect
                    }
                    PhoneJournalRootEffectAction.NONE -> Unit
                }
                if (pairingOpen || !pairingCommitted || !confirmed || journalRefused) {
                    return@LaunchedEffect
                }
                val path = pendingJournalLinkPath
                if (path != null) {
                    pendingJournalLinkPath = null
                    keyedViewer = activeKeyedViewer
                    journalTarget = JournalSheetTarget.Path(path)
                    journalVisitedPath = null
                    showJournal()
                    return@LaunchedEffect
                }
                if (pendingSocialJoinOpen) {
                    pendingSocialJoinOpen = false
                    val spaceRef = heldSocialJoinStore.read()
                    if (spaceRef != null) {
                        keyedViewer = activeKeyedViewer
                        journalTarget = JournalSheetTarget.SocialJoin(spaceRef)
                        journalVisitedPath = null
                        showJournal()
                    }
                }
            }
            val lastRefreshedKeyedPush = remember { mutableStateOf(activeKeyedPairing) }
            LaunchedEffect(activeKeyedPairing) {
                if (lastRefreshedKeyedPush.value != activeKeyedPairing) {
                    lastRefreshedKeyedPush.value = activeKeyedPairing
                    pushFactsExecutor?.execute { refreshJournalPush(stores.pushDeliveryState, repair = true) }
                }
            }
            val lastKeyedCleared = remember { mutableStateOf(keyedCleared) }
            LaunchedEffect(keyedCleared) {
                if (keyedCleared > lastKeyedCleared.value) {
                    lastKeyedCleared.value = keyedCleared
                    resetNoticeTestState(clearSupportedScope = true)
                    clearPendingNotice()
                }
            }
            val activeNoticeScope = noticeScope(
                (pairingSnapshot as? PairingGraphSnapshot.Committed)?.pairing?.instanceId ?: activeKeyedPairing?.instanceId,
                (pairingSnapshot as? PairingGraphSnapshot.Committed)?.pairing?.clientCertFingerprint ?: activeKeyedPairing?.clientCertFingerprint,
            )
            val lastNoticeTestScope = remember { mutableStateOf(activeNoticeScope) }
            LaunchedEffect(activeNoticeScope) {
                if (lastNoticeTestScope.value != activeNoticeScope) {
                    lastNoticeTestScope.value = activeNoticeScope
                    resetNoticeTestState(clearSupportedScope = true)
                }
            }
            val noticeDoorState = noticeStateId
            val noticeOpenIsItem = noticeItemPath(pendingNotice?.openPath)
            val noticeHistorySupported = activeNoticeScope.isNotEmpty() && noticeSupportedScope == activeNoticeScope
            val openEarlier = remember { { openEarlierNotices() } }
            val retryNotice = remember { { retryHeldNotice() } }
            val onNoticePaneOpened = remember { { ensureNoticeSupportProbed() } }
            // Holds the pairing on screen now: a delayed action is rejected after the owner changes it.
            val canUsePush = stores.journalPushControls(
                shown = pairingSnapshot,
                shownKeyed = activeKeyedPairing,
            ) {
                keyedVacant && approval?.waitingForMark != true && approval?.approvalPending != true
            }
            val noticeConfirmed = if (activeKeyedPairing != null) !AgeSignalGate.closed() else journalConfirmed
            val noticeProbeOnline = if (activeKeyedPairing != null) admittedInfo != null else true
            val noticeDoor = PhoneNoticeDoor(
                controlsAvailable = canUsePush(),
                stateId = noticeDoorState,
                openIsItem = noticeOpenIsItem,
                historySupported = noticeHistorySupported,
                probeKey = "$activeNoticeScope|$noticeConfirmed|$noticeProbeOnline",
                onEarlier = openEarlier,
                onRetry = retryNotice,
                onOpened = onNoticePaneOpened,
            )
            LaunchedEffect(
                pendingNotice?.nonce,
                pendingNotice?.navigated,
                noticeRetryEpoch,
                noticeHoldForRetry,
                journalConfirmed,
                pairingOpen,
                pairingSnapshot.sequenceNumber,
                admittedInfo,
                confirmedKeyed,
                keyedProbeDone,
            ) {
                if (browserHost != null && !keyedProbeDone && admittedInfo == null &&
                    pairingSnapshot !is PairingGraphSnapshot.Committed
                ) {
                    return@LaunchedEffect
                }
                val pending = pendingNotice ?: return@LaunchedEffect
                val scope = currentNoticeScope()
                when (noticeTurn(pending, scope, noticeHoldForRetry)) {
                    NoticeTurn.Drop -> {
                        dropStaleNotice(pending.nonce)
                        return@LaunchedEffect
                    }
                    NoticeTurn.Wait -> return@LaunchedEffect
                    NoticeTurn.Probe -> Unit
                }
                if (!noticeMayNavigate(pending, scope, noticeConfirmed, !pairingOpen)) return@LaunchedEffect
                if (approval != null && admitted == null && pairingSnapshot !is PairingGraphSnapshot.Committed) {
                    approval.awaitLaunch()
                    if (pendingNotice?.nonce != pending.nonce) return@LaunchedEffect
                }
                val nonce = pending.nonce
                val probe = withContext(Dispatchers.IO) {
                    PhoneJournalTestHooks.noticeProbeOverride?.invoke() ?: probePairedNotice(stores)
                }
                recordNoticeProbeSupport(scope, probe)
                val current = pendingNotice
                if (current == null || current.nonce != nonce) return@LaunchedEffect
                when (noticeTurn(current, currentNoticeScope(), noticeHoldForRetry)) {
                    NoticeTurn.Drop -> {
                        dropStaleNotice(current.nonce)
                        return@LaunchedEffect
                    }
                    NoticeTurn.Wait -> return@LaunchedEffect
                    NoticeTurn.Probe -> Unit
                }
                val applied = applyNoticeProbe(current, probe)
                val path = applied.destination.path
                val stateId = applied.destination.stateId
                if (path != null) {
                    val resolvedKeyedViewer = if (activeKeyedPairing != null) {
                        browserHost?.currentAdmittedViewer()?.takeIf {
                            !AgeSignalGate.closed() &&
                                noticeScope(it.pairing.instanceId, it.pairing.clientCertFingerprint) == scope
                        }
                    } else null
                    if (activeKeyedPairing != null && resolvedKeyedViewer == null) {
                        val offline = applyNoticeProbe(current, NoticeProbe.Offline)
                        pendingNotice = offline.pending
                        showNoticeState(offline.destination.stateId ?: NOTICE_STATE_OFFLINE)
                    } else {
                        pendingNotice = applied.pending
                        noticeStateId = null
                        keyedViewer = resolvedKeyedViewer
                        journalTarget = JournalSheetTarget.Path(path)
                        journalVisitedPath = null
                        showJournal()
                    }
                } else {
                    pendingNotice = applied.pending
                    if (stateId != null) {
                        showNoticeState(stateId)
                    } else if (applied.pending == null) {
                        noticeStateId = null
                    }
                }
            }
            val viewer = keyedViewer?.takeIf {
                browserHost != null && browserHost.pairingStillCurrent(it.pairing, it.sessionEpoch)
            }
            val legacyViewer = keyedViewer == null && admittedInfo == null &&
                pairingSnapshot is PairingGraphSnapshot.Committed && journalConfirmed && !journalRefused
            val connection = journalConnection(
                keyedViewer,
                isHere = {
                    admittedPairing == it.pairing &&
                        browserHost != null && browserHost.pairingStillCurrent(it.pairing, it.sessionEpoch)
                },
                onlyLost = {
                    browserHost != null && browserHost.pairingStillCurrent(it.pairing, it.sessionEpoch)
                },
            )
            val journalCounts = journalCountsAsOpen(
                opened = journalOpen,
                on = connection,
                olderPairing = legacyViewer,
                waiting = awaitsKeyed,
                besideHome = journalResting != null,
            )
            androidx.compose.runtime.SideEffect {
                if (journalCloses(journalOpen, journalCounts, connection, displayedSnapshot() is PairingGraphSnapshot.Committed)) {
                    journalOpen = false
                    keyedViewer = null
                }
            }
            val journalSheetOpenState = journalCounts && !pairingOpen && (viewer != null || legacyViewer || restsOffline)
            val aboutFacts = remember { readAndroidAboutFacts(this) }
            val distanceSystem = remember {
                val locale = resources.configuration.locales.let { listed ->
                    if (listed.isEmpty) java.util.Locale.getDefault() else listed[0]
                }
                val name = if (Build.VERSION.SDK_INT >= 28) {
                    val system = android.icu.util.LocaleData.getMeasurementSystem(
                        android.icu.util.ULocale.forLocale(locale),
                    )
                    if (system == android.icu.util.LocaleData.MeasurementSystem.SI) "SI" else "US"
                } else {
                    measurementSystemNameBeforeApi28(locale.country)
                }
                distanceSystem(name)
            }
            val sourceOrder = (sourcesViewModel.sourcesState as? LoadState.Loaded)
                ?.value?.sources?.map { it.sourceId }.orEmpty()
            val effectiveJournalVersion = if (keyedInfo != null) keyedVersionReading else snapshot?.status?.journalVersion
            var aboutSnapshotEpoch by remember { mutableStateOf(0L) }
            val aboutBlock = rememberPhoneAboutBlock(
                aboutFacts, effectiveJournalVersion, aboutSnapshotEpoch,
            )
            Box(Modifier.fillMaxSize()) {
            val calendarSession = CalendarRuntimes.current
            val shared = (application as PhoneApplication).sharedSources
            val known by shared.known.collectAsState()
            val visiblePairing = keyedInfo?.first ?: currentPairing
            val activeConfirmed = keyedInfo != null || (journalConfirmed && !journalRefused)
            val activeOnline = admittedInfo != null || snapshot?.status?.online == true
            val visibleSources = known?.takeIf { activeConfirmed && (keyedInfo != null || snapshot?.status?.refused != true) &&
                it.first == visiblePairing?.clientCertFingerprint }?.second
            val catalogClient = (application as PhoneApplication).sourcesCatalog
            val catalogEntry by catalogClient.state.collectAsState()
            val journalOpenableNow = (activeKeyedViewer != null && !AgeSignalGate.closed()) ||
                (pairingSnapshot is PairingGraphSnapshot.Committed && journalConfirmed && !journalRefused)
            val visibleCatalogState = catalogEntry
                .takeIf { activeConfirmed && it.first == visiblePairing?.clientCertFingerprint }
                ?.second
                ?: PhoneCatalogUiState(status = PhoneCatalogStatus.UNPAIRED)
            val tilesClient = (application as PhoneApplication).tilePins
            val homeOrderStore = (application as PhoneApplication).homeOrder
            val tilesEntry by tilesClient.state.collectAsState()
            // Only the confirmed pairing's own list reaches `home`.
            val visibleTilesState = tilesEntry
                .takeIf { activeConfirmed && it.pairing == visiblePairing?.clientCertFingerprint }
                ?: PhoneTilesUiState()
            val orderPairing = visiblePairing?.clientCertFingerprint
            var homeOrderKeys by remember(orderPairing) { mutableStateOf(homeOrderStore.read(orderPairing)) }
            LaunchedEffect(Unit) {
                (application as PhoneApplication).notifyJournalConnectivity()
            }
            val selfClientIds = buildSet {
                visiblePairing?.clientCertFingerprint?.takeIf { it.isNotBlank() }?.let(::add)
                visibleSources?.selfCid?.takeIf { it.isNotBlank() }?.let(::add)
            }
            val mergedReviewCount = mergedStagedReviews(importBinding.state, visibleCatalogState.stagedReviews).size
            val identityConfirmed = admittedInfo != null || confirmedKeyed != null ||
                (pairingSnapshot is PairingGraphSnapshot.Committed && journalConfirmed)
            var startedLocally by remember { mutableStateOf(hapticsStore.getBoolean("home-started", false)) }
            val enterHome: () -> Unit = {
                startedLocally = true
                hapticsStore.edit().putBoolean("home-started", true).apply()
            }
            LaunchedEffect(identityConfirmed) {
                if (identityConfirmed && !startedLocally) enterHome()
            }
            val hasPendingImports = importBinding.state.rows.isNotEmpty() || importBinding.state.interrupted
            val mergedStatus = snapshot?.status?.applyStatusOverlay(
                PhoneStatusOverlay(
                    admissionActive = admittedInfo != null,
                    admissionPairedOffline = admittedInfo == null && confirmedKeyed != null,
                    journalVersion = keyedVersionReading,
                    pairingToFinish = (approval?.approvalPending == true || approval?.waitingForMark == true) &&
                        keyedInfo == null && currentPairing == null,
                    waitingForMark = approval?.waitingForMark == true,
                    mergedImportReviewCount = mergedReviewCount,
                ),
            )
            val mergedDefaultDetailStatus = if (snapshot != null && mergedStatus != null) {
                phoneDefaultDetailStatusOf(
                    LoadState.Loaded(snapshot.copy(status = mergedStatus)),
                    hasPendingImports = hasPendingImports,
                )
            } else phoneDefaultDetailStatusOf(statusState, hasPendingImports = hasPendingImports)
            val calendarBinding = PhoneCalendarBinding(
                state = calendarPaneState,
                heldForJournal = snapshot?.status?.calendarHeldForJournal == true,
                onHistory = { kind -> calendarSession?.setHistory(kind) },
                onSelected = { id, selected -> calendarSession?.setSelected(id, selected) },
                onPrimary = { calendarSession?.primary() },
                onAbandon = { calendarSession?.abandon() },
                onRequestPermission = { requestCalendarPermission() },
                onOpened = { calendarSession?.refreshPreview() },
                onRetry = { calendarSession?.runCheck(interactive = true); calendarSession?.refreshPreview() },
                onTurnOff = { calendarSession?.turnOff() },
                onOpenSettings = { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName"))) },
            )
            val glowBindingValue = if (BuildConfig.GLOW) {
                val phoneApp = application as PhoneApplication
                val pendingGlow by phoneApp.pendingShortcutGlow.collectAsState()
                val glowPeer by phoneApp.glow.peer.collectAsState()
                val keyedAdmissionPending = (approval != null && !keyedProbeDone && admitted == null &&
                    pairingSnapshot !is PairingGraphSnapshot.Committed) ||
                    (confirmedKeyed != null && admitted == null && !AgeSignalGate.closed()) ||
                    (admitted != null && admitted.isAlive() && glowPeer != admitted.pairing.clientCertFingerprint && !AgeSignalGate.closed())
                glowBinding(
                    activity = this@PhoneShellActivity,
                    pendingGlow = pendingGlow,
                    keyedAdmissionPending = keyedAdmissionPending,
                    blockedByPairingOrMark = pairingOpen || isAwaitingMarkConfirmation(),
                    onConsumePendingGlow = phoneApp::clearPendingShortcutGlow,
                    onJournalMissing = {
                        if (noJournal) {
                            incomingDetail = ((incomingDetail?.first ?: 0L) + 1L) to PhoneRoute.SourceDetail("glow")
                        }
                    },
                    onDismissJournalForGlow = ::closeJournalSheet,
                    afterTile = { open ->
                        leaveTile()
                        onceTileIsGone(open)
                    },
                )
            } else null
            androidx.compose.runtime.CompositionLocalProvider(
                LocalPhoneSwitchesRecovery provides PhoneSwitchesRecoveryBinding(
                    onRetryRead = { done ->
                        intake.retryReadSwitches(container) { readable, nextState ->
                            wishStoreState = nextState
                            sourcesViewModel.refresh()
                            statusViewModel.refresh()
                            done(readable)
                        }
                    },
                    onResetToAllOff = { done ->
                        intake.resetUnreadableSwitches(container) { outcome, nextState ->
                            wishStoreState = nextState
                            sourcesViewModel.refresh()
                            statusViewModel.refresh()
                            done(outcome)
                        }
                    },
                    onGetHelp = { detail ->
                        val facts = aboutFacts
                        runCatching {
                            startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse(
                                        supportReportUrl(
                                            version = facts.versionName,
                                            build = facts.build,
                                            osVersion = facts.osVersion,
                                            state = switchesUnreadableSupportState(detail),
                                            about = aboutBlock,
                                        ),
                                    ),
                                ),
                            )
                        }
                    },
                    onCopyDetail = { detail ->
                        runCatching {
                            getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                                clipboard.setPrimaryClip(ClipData.newPlainText(phoneText("android.migration.technical.details"), detail))
                                true
                            } ?: false
                        }.getOrDefault(false)
                    },
                ),
                LocalPhoneNoticeDoor provides noticeDoor,
                LocalPhoneRemoval provides PhoneRemoval(
                    target = if (journal == null) null else admitted ?: confirmedKeyed ?: currentPairing ?: live,
                    enabled = (admitted == null && confirmedKeyed == null) || mayForget,
                ),
                LocalPhoneGlow provides glowBindingValue,
                LocalPhoneImport provides importBinding,
                LocalPhoneCalendar provides calendarBinding,
                LocalPhoneSharedSources provides PhoneSharedSourceInfo(visibleSources) { shared.refresh(detail = true) },
                LocalPhoneTiles provides PhoneTilesBinding(
                    state = visibleTilesState,
                    journalOffline = !activeOnline && (confirmedKeyed != null || snapshot?.status?.online == false),
                    savedOrder = homeOrderKeys,
                    onSaveOrder = { keys ->
                        homeOrderKeys = keys
                        homeOrderStore.write(orderPairing, keys)
                    },
                    onOpenTile = { pin ->
                        openTile(WebTileEntry.CARD, pin.tileId)
                    },
                    onUnpin = { id -> tilesClient.unpin(id) },
                    onHomeVisible = tilesClient::setHomeVisible,
                    open = sideTile?.copy(drawn = dashboardLock.tileBeside),
                    onLeave = ::leaveTile,
                    onRightSide = { side -> onRightSide(side?.let { Rect(it.left, it.top, it.right, it.bottom) }) },
                ),
                LocalPhoneSourcesCatalog provides PhoneSourcesCatalogBinding(
                    state = visibleCatalogState,
                    selfClientIds = selfClientIds,
                    journalOpenable = journalOpenableNow,
                    onRefresh = { catalogClient.refresh(force = true) },
                    onOpenJournalPath = { path -> openJournalAt(path) },
                ),
                LocalPhoneWatchSource provides watchPage,
                LocalPhoneObsidian provides PhoneObsidianBinding(
                    state = obsidianPaneState,
                    onChoose = { chooseObsidianFolder() }, onEnable = { enableObsidian() },
                    onOff = { ObsidianRuntimes.current?.turnOff() }, onPause = { ObsidianRuntimes.current?.pause() },
                    onResume = { ObsidianRuntimes.current?.resume() },
                    onRetry = { ObsidianRuntimes.current?.check(interactive = true) },
                    onPassiveRefresh = { ObsidianRuntimes.current?.checkPassive() },
                    onContinue = { ObsidianRuntimes.current?.continueWarning() },
                    onCancel = { ObsidianRuntimes.current?.cancelWarning() },
                ),
                LocalPhoneScreenshots provides PhoneScreenshotsBinding(
                    state = screenshotsPaneState,
                    onChoose = { chooseScreenshotsFolder() },
                    onHistory = { choice -> ScreenshotsRuntimes.current?.setHistory(choice) },
                    onConfirm = { ScreenshotsRuntimes.current?.confirm() },
                    onOff = { ScreenshotsRuntimes.current?.turnOff() },
                    onRetry = { ScreenshotsRuntimes.current?.retryUnread() },
                    onPause = { ScreenshotsRuntimes.current?.pause() },
                    onResume = { ScreenshotsRuntimes.current?.resume() },
                ),
                LocalPhoneFolders provides PhoneFoldersBinding(
                    state = foldersPaneState.copy(
                        paired = admittedInfo != null || confirmedKeyed != null || pairingSnapshot is PairingGraphSnapshot.Committed && journalConfirmed,
                        offline = admittedInfo == null && (confirmedKeyed != null || snapshot?.status?.online == false),
                        backgroundCheckProven = true,
                        photoLocationState = photoLocationState,
                        photoLocationCopyTier = resolvePhotoLocationCopyTier(Build.VERSION.SDK_INT),
                        photoLocationPrePromptHandled = photoLocationPrePromptHandled,
                        photoLocationRequestInFlight = photoLocationRequestInFlight,
                    ),
                    onAddFolder = { launchFoldersPicker(regrantFolderId = null) },
                    onRegrantFolder = { id -> launchFoldersPicker(regrantFolderId = id) },
                    onSelectSpan = { id, span -> FoldersRuntimes.current?.selectSpan(id, span) },
                    onRefreshPreview = { id, span -> FoldersRuntimes.current?.refreshPreview(id, span) },
                    onSetKinds = { id, kinds -> FoldersRuntimes.current?.setKinds(id, kinds) },
                    onSetIncludeSoftwarePackages = { id, enabled ->
                        FoldersRuntimes.current?.setIncludeSoftwarePackages(id, enabled)
                    },
                    onSetFacet = { id, facet -> FoldersRuntimes.current?.setFacet(id, facet) },
                    onConfirm = { id, span -> FoldersRuntimes.current?.confirm(id, span) },
                    onPause = { id -> FoldersRuntimes.current?.pause(id) },
                    onResume = { id -> FoldersRuntimes.current?.resume(id) },
                    onTurnOff = { id -> FoldersRuntimes.current?.turnOff(id) },
                    onTurnOn = { id -> FoldersRuntimes.current?.turnOn(id) },
                    onRemove = { id -> FoldersRuntimes.current?.remove(id) },
                    onCheckNow = { id -> FoldersRuntimes.current?.checkNow(id) },
                    onClearPickerNotice = { FoldersRuntimes.current?.clearPickerNotice() },
                    onConsumeNewlyAdded = { FoldersRuntimes.current?.consumeNewlyAddedFolderId() },
                    onOptInFolderPhotos = { id -> FoldersRuntimes.current?.optInFolderPhotos(id) },
                    onSetPhotoPathOptedIn = { id, optedIn -> FoldersRuntimes.current?.setPhotoPathOptedIn(id, optedIn) },
                    onSetPhotoInterpretation = { id, interp -> FoldersRuntimes.current?.setPhotoInterpretation(id, interp) },
                    onSetPhotoKeepOriginals = { id, enabled -> FoldersRuntimes.current?.setPhotoKeepOriginals(id, enabled) },
                    onScanOlderPhotos = { id -> FoldersRuntimes.current?.scanOlderPhotos(id) },
                    onUnlockPhotoHistory = { id, range -> FoldersRuntimes.current?.unlockPhotoHistory(id, range) },
                    onContinuePhotoLocationsPrompt = { action -> continuePhotoLocationsPrompt(action) },
                    onSkipPhotoLocationsPrompt = { action -> skipPhotoLocationsPrompt(action) },
                    onOpenPhotoLocationsSettings = { openPhotoLocationsAppSettings() },
                ),
                LocalPhoneStatusNow provides remember(statusViewModel) {
                    PhoneStatusNow { statusViewModel.nowEpochMs }
                },
                LocalJournalConfirmed provides identityConfirmed,
                LocalPhoneIntake provides intakeSnapshot,
                LocalPhoneHeldSegments provides PhoneHeldSegmentsBinding(
                    items = heldFailedSegments?.takeIf { it.first == destination }?.second.orEmpty(),
                    onRefresh = { refreshHeldFailedSegments() },
                    onRemove = { segmentId, onDone -> retireHeldFailedSegment(segmentId, onDone) },
                ),
                LocalPhoneDistanceSystem provides distanceSystem,
                LocalPhoneSourceOrder provides sourceOrder,
            ) {
            val dashboardViewer = viewer ?: activeKeyedViewer?.takeIf { admittedPairing != null }
            val dashboardPairing = when {
                dashboardViewer != null -> dashboardViewer.pairing
                restsOffline -> activeKeyedPairing
                legacyViewer -> (pairingSnapshot as PairingGraphSnapshot.Committed).pairing
                else -> null
            }
            val closeJournalFromUser: () -> Unit = {
                val activeViewer = dashboardViewer
                if (activeViewer != null) {
                    if (keyedViewer == activeViewer) {
                        val fromTile = journalTarget is JournalSheetTarget.TileRecord
                        val reveal = dashboardLock.canRevealTile
                        journalOpen = false
                        keyedViewer = null
                        clearNoticeOnClose()
                        if (fromTile) webTiles().onSheetClosed(reveal)
                        afterJournal(keyed = true)
                    }
                } else {
                    // Only the owner's own close of a sheet a tile handed off to brings the tile back,
                    // and only when neither the app's lock nor the page's own covers that sheet.
                    val fromTile = journalTarget is JournalSheetTarget.TileRecord
                    val reveal = dashboardLock.canRevealTile
                    journalOpen = false
                    clearNoticeOnClose()
                    if (fromTile) webTiles().onSheetClosed(reveal)
                    afterJournal(keyed = false)
                }
            }
            val journalSlot: @androidx.compose.runtime.Composable (PhoneJournalPlace) -> Unit = { place ->
                androidx.compose.runtime.SideEffect {
                    journalResting = place as? PhoneJournalPlace.Resting
                    dashboardPairing?.let(dashboardLock::showing)
                }
                if (dashboardPairing != null && !AgeSignalGate.closed()) {
                    val viewer = dashboardViewer
                    val tilesClient = (application as PhoneApplication).tilePins
                    val activeOnline = admittedInfo != null || snapshot?.status?.online == true
                    val capable by tilesClient.continuityPairing.collectAsState()
                    val backCapablePairing by tilesClient.backPairing.collectAsState()
                    val backCapable = PhoneJournalTestHooks.dashboardBackCapableOverride
                        ?: (backCapablePairing == dashboardPairing)
                    // 🔴 The theme is applied INSIDE `PhoneShell`, and the journal is a sibling of it
                    // rather than a child — so it had been drawing on Material's stock scheme: a
                    // lavender header, a purple `close`, a purple `try again`. The journal is the
                    // app's content half and cannot be the one surface in a different palette.
                    androidx.compose.runtime.key(viewer ?: dashboardPairing) {
                        val checkScope = androidx.compose.runtime.rememberCoroutineScope()
                        val check = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
                        // Saves and import receipts stay with the journal this sheet was opened on.
                        val pageJournal = remember(viewer, dashboardPairing, browserHost, restsOffline) {
                            when {
                                viewer != null -> browserHost?.let { keyedPageJournal(it, viewer) }
                                restsOffline -> null
                                else -> committedPageJournal(
                                    dashboardPairing,
                                    ::displayedSnapshot,
                                    JournalBrowserUpstreamAdapter(stores.publisher, stores.handshakeGuard),
                                )
                            }
                        }
                        PhoneTheme {
                            JournalSheet(
                                pageJournal = pageJournal,
                                shown = journalSheetOpenState && place != PhoneJournalPlace.Away &&
                                    (!restsOffline || viewer != null || place is PhoneJournalPlace.Resting),
                                resting = place as? PhoneJournalPlace.Resting,
                                placeToReturnTo = {
                                    journalVisitedPath
                                        ?.takeIf { journalVisitedOn == dashboardPairing && dashboardLock.placeIsOpen }
                                        ?.let(JournalSheetTarget::Path)
                                },
                                onTileRecordLeft = {
                                    val reveal = dashboardLock.canRevealTile
                                    journalTarget = JournalSheetTarget.Normal()
                                    webTiles().onSheetClosed(reveal)
                                },
                                mayPrepare = capable == dashboardPairing && activeOnline && !pairingOpen &&
                                    !dashboardLock.settingsOpen && !journalOpen && pendingNotice == null,
                                backCapable = backCapable,
                                online = PhoneJournalTestHooks.journalOnline ?: activeOnline,
                                wake = {
                                    PhoneJournalTestHooks.onJournalLookedFor?.invoke()
                                    if (awaitsKeyed) {
                                        browserHost?.reconnectIfConfirmed()
                                    } else if (check[0]?.isActive != true) {
                                        check[0] = checkScope.launch {
                                            if (viewer == null) withContext(Dispatchers.IO) {
                                                runCatching { container.controller.probePlStatus() }
                                            }
                                            statusViewModel.refresh()
                                            tilesClient.refresh()
                                        }
                                    }
                                },
                                deviceLock = dashboardLock,
                                presentation = currentMarkPresentation,
                                sessionFactory = {
                                    if (viewer != null && browserHost != null) {
                                        LiveJournalSheetSession(
                                            JournalBrowserSession(
                                                pairing = {
                                                    viewer.pairing.takeIf {
                                                        browserHost.pairingStillCurrent(viewer.pairing, viewer.sessionEpoch)
                                                    }
                                                },
                                                accessStillCurrent = {
                                                    !AgeSignalGate.closed() &&
                                                        browserHost.pairingStillCurrent(viewer.pairing, viewer.sessionEpoch)
                                                },
                                                upstreamFactory = {
                                                    browserHost.browserUpstream(viewer.pairing, viewer.sessionEpoch)
                                                },
                                                diag = { PhoneDiagLog.emit(it) },
                                                originKeeper = browserHost.originKeeper,
                                                requestLocale = { journalLocaleHeaderValue() },
                                            ),
                                        )
                                    } else if (restsOffline) {
                                        throw java.io.IOException("offline")
                                    } else PhoneJournalTestHooks.sessionOverride?.invoke()
                                        ?: LiveJournalSheetSession(
                                            JournalBrowserSession(
                                                publisher = stores.publisher,
                                                upstreamFactory = JournalBrowserUpstreamAdapter(stores.publisher, stores.handshakeGuard),
                                                diag = { PhoneDiagLog.emit(it) },
                                                originKeeper = stores.journalBrowserOrigins,
                                                requestLocale = { journalLocaleHeaderValue() },
                                            ),
                                        )
                                },
                                onClose = closeJournalFromUser,
                                onPairingRepair = { openPairingRepairFromJournalSheet(keyed = viewer != null || restsOffline) },
                                target = journalTarget,
                                navigationSequence = journalOpenSequence,
                                onVisitedUrl = { url ->
                                    journalVisitedPath = visitedInAppJournalPathFromUrl(url)
                                    journalVisitedOn = dashboardPairing
                                    journalAnswerDue = false
                                },
                                openAuthBrowser = ::launchAuthBrowser,
                                probeSocialStatus = {
                                    PhoneJournalTestHooks.socialStatusProbeOverride?.invoke()
                                        ?: probePairedSocialStatus(stores)
                                },
                                isCurrentInvite = ::isCurrentInvite,
                                onSocialJoinHandedOff = { spaceRef, joinPath ->
                                    val result = clearCurrentInvite(spaceRef)
                                    if (result != HeldInviteClear.Mismatch) {
                                        journalTarget = JournalSheetTarget.Path(joinPath)
                                    }
                                    result
                                },
                                onOpenedJournalRoot = {
                                    journalTarget = JournalSheetTarget.Normal(heldSpaceRef = null)
                                },
                                onDiscardHeldInvite = { spaceRef ->
                                    val result = clearCurrentInvite(spaceRef)
                                    if (result == HeldInviteClear.Cleared) {
                                        journalOpen = false
                                        keyedViewer = null
                                        triggerImportReconciliation()
                                        (application as PhoneApplication).sourcesCatalog.refresh(force = true)
                                    }
                                    result
                                },
                                noticeIntent = pendingNotice?.nonce,
                                noticePath = pendingNotice?.openPath,
                                noticeWatchEpoch = noticeWatchEpoch,
                                onNoticeReading = ::onNoticeReading,
                                onNoticePageFailed = ::onNoticePageFailed,
                                onNoticeRetired = ::onNoticeRetired,
                                onNoticeDeparted = ::onNoticeDeparted,
                                onNoticeWatchTimedOut = ::onNoticeWatchTimedOut,
                                onNoticeInlineRetry = ::onNoticeInlineRetry,
                                noticeWatchRetry = noticeHoldForRetry &&
                                    pendingNotice?.navigated == true &&
                                    noticeItemPath(pendingNotice?.openPath),
                                onNoticeRetry = ::retryHeldNotice,
                            )
                        }
                    }
                }
            }
            val localFirstOpen = !startedLocally && !pendingSetupRequest && pendingTileId == null &&
                shouldShowWelcome(wishes = wishStoreState, pairing = pairingSnapshot)
            if (localFirstOpen && emptyKeyedSlot == null && !pairingOpen && incomingDetail == null) {
                androidx.compose.material3.CircularProgressIndicator()
            } else PhoneObserverScreen(
                deck = PhoneObserverDeckState(
                    loadState = sourcesViewModel.sourcesState,
                    status = heldWhileCovered(mergedStatus, covered = pairingOpen),
                    waiting = snapshot?.waiting.orEmpty(),
                    defaultDetailStatus = mergedDefaultDetailStatus,
                    extraSourceIds = if (watchPage != null) listOf(WatchCourierStrings.WATCH) else emptyList(),
                    showWelcome = noJournal && localFirstOpen,
                    version = appVersion,
                    aboutBlock = aboutBlock,
                ),
                sourceActions = PhoneObserverSourceActions(
                    onToggle = { id, wish ->
                        when (screenToggleRoute(id, wish, fromDetail = true)) {
                            ScreenToggleAction.Proceed -> {
                                onSourceWish(id, wish)
                                wishStoreState = intake.readWishStoreState()
                            }
                            ScreenToggleAction.OpenDetail -> Unit
                            ScreenToggleAction.LaunchConsent -> {
                                val mediaProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                                if (mediaProjectionManager != null) {
                                    screenConsentLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
                                }
                            }
                            ScreenToggleAction.TurnOff -> {
                                intake.endScreenFromOwner(container)
                                sourcesViewModel.refresh()
                                wishStoreState = intake.readWishStoreState()
                            }
                            ScreenToggleAction.OpenCalendarSetup -> {
                                incomingDetail = ((incomingDetail?.first ?: 0L) + 1L) to PhoneRoute.CalendarSetup
                            }
                            ScreenToggleAction.TurnOffCalendar -> {
                                CalendarRuntimes.current?.turnOff()
                                sourcesViewModel.refresh()
                                wishStoreState = intake.readWishStoreState()
                            }
                            ScreenToggleAction.OpenScreenshotsSetup -> openScreenshots()
                            ScreenToggleAction.TurnOffScreenshots -> {
                                ScreenshotsRuntimes.current?.turnOff()
                                sourcesViewModel.refresh()
                                wishStoreState = intake.readWishStoreState()
                            }
                        }
                    },
                    onStartObserving = {
                        intake.onStartObserving(container)
                        sourcesViewModel.refresh()
                    },
                    onGrantPermissions = { sourceId -> routePermissionRequest(sourceId, priorWishFor(sourceId)) },
                    onRefreshStatus = statusViewModel::refresh,
                    onManageLocalStorage = {
                        try {
                            startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
                        } catch (_: ActivityNotFoundException) {
                            startActivity(Intent(Settings.ACTION_SETTINGS))
                        }
                    },
                    onOpenLocationSettings = {
                        runCatching {
                            startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }
                    },
                    onRetryAudioOff = {
                        intake.turnAudioOffFromApp()
                        sourcesViewModel.refresh()
                    },
                    onDismissScreenFailure = {
                        container.dismissScreenFailure()
                        sourcesViewModel.refresh()
                    },
                    onStartLocal = enterHome,
                    onExitApp = { moveTaskToBack(true) },
                ),
                journalState = PhoneJournalShellState(
                    paired = admittedInfo != null || confirmedKeyed != null || approval?.waitingForMark == true || approval?.approvalPending == true || pairingSnapshot is PairingGraphSnapshot.Committed,
                    markPresentation = currentMarkPresentation,
                    sheetOpen = journalSheetOpenState,
                    rests = (journalOpenableNow || awaitsKeyed) && (journalRestRefused == null || journalRestRefused != dashboardPairing),
                    asked = journalAsked,
                    canSwipeUp = journalOpenableNow,
                    pairingOpen = pairingOpen,
                    facts = journalFacts,
                    mutationFailed = journalMutationFailed,
                    mutationFromThisDevice = journalMutationFromThisDevice,
                    deviceChoicePending = phoneDeviceChoicePending(
                        journalConfirmed = journalConfirmed,
                        provenance = (pairingSnapshot as? PairingGraphSnapshot.Committed)?.provenance,
                        migrationInventorySettled = migrationInventorySettled,
                        migrationStoreUnavailable = migrationStoreUnavailable,
                        migrationRecord = migrationRecord,
                    ),
                ),
                journalActions = PhoneJournalShellActions(
                    onOpenJournal = {
                        val resting = journalResting
                        if (resting != null && journalSheetOpenState && (resting.behind || heldSocialJoinStore.read() == null)) {
                            // It is already there: what is on top closes and the page stays as it is.
                            bringJournalForward()
                        } else if (activeKeyedViewer != null) {
                            val liveViewer = browserHost?.currentAdmittedViewer()
                            if (liveViewer != null && !AgeSignalGate.closed()) {
                                keyedViewer = liveViewer
                                journalTarget = JournalSheetTarget.Normal(heldSpaceRef = heldSocialJoinStore.read())
                                journalVisitedPath = null
                                showJournal()
                            }
                        } else if (approval != null && (approval.waitingForMark || approval.approvalPending || confirmedKeyed != null)) {
                            approval.resume(stores)
                        } else if (pairingSnapshot is PairingGraphSnapshot.Committed && journalConfirmed && !journalRefused) {
                            journalTarget = JournalSheetTarget.Normal(heldSpaceRef = heldSocialJoinStore.read())
                            journalVisitedPath = null
                            showJournal()
                        } else if (isAwaitingMarkConfirmation()) {
                            pairingViewModel.dispatch(PhonePairingEvent.OpenMark, container.controller, stores)
                        }
                    },
                    onSetOneUp = { installPickerOpen = true },
                    onAlreadyHaveOne = {
                        pairingViewModel.dispatch(PhonePairingEvent.OpenEntry, container.controller, stores)
                    },
                    onConfirmMark = {
                        if (approval?.waitingForMark == true || approval?.approvalPending == true) {
                            approval.resume(stores)
                        } else if (isAwaitingMarkConfirmation()) {
                            pairingViewModel.dispatch(PhonePairingEvent.OpenMark, container.controller, stores)
                        }
                    },
                    onDismissPairing = {
                        pairingViewModel.dispatch(
                            pairingBackEvent(
                                panelOpen = panel != null,
                                session = pairingViewModel.pairingState.session,
                            ),
                            container.controller,
                            stores,
                        )
                    },
                    onCheckConnection = checkConnection@{
                        if (admitted != null) {
                            connectionCheck = CHECK_CONNECTION_RUNNING
                            shellScope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching { admitted.probe() }.getOrDefault(false)
                                }
                                connectionCheck = if (journal.observed.value === admitted) {
                                    if (ok) CHECK_CONNECTION_REACHED else CHECK_CONNECTION_UNREACHED
                                } else null
                            }
                            return@checkConnection
                        }
                        val offlineKeyed = confirmedKeyed
                        if (offlineKeyed != null && journal != null) {
                            if (AgeSignalGate.closed()) {
                                connectionCheck = null
                                return@checkConnection
                            }
                            val startCleared = journal.cleared.value
                            connectionCheck = CHECK_CONNECTION_RUNNING
                            shellScope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        stores.acquireKeyed(offlineKeyed.pairing, stop = { AgeSignalGate.closed() })
                                    }.getOrDefault(KeyedJournal.Unavailable)
                                }
                                connectionCheck = when {
                                    result is KeyedJournal.Admission ->
                                        if (journal.observed.value === result) CHECK_CONNECTION_REACHED else null
                                    result === KeyedJournal.Unavailable &&
                                        confirmedKeyed == offlineKeyed &&
                                        journal.cleared.value == startCleared -> CHECK_CONNECTION_UNREACHED
                                    else -> null
                                }
                            }
                            return@checkConnection
                        }
                        // ⚠ The probe was already real; what was missing was any sign it had run.
                        // Tapping produced no spinner, no result and no timestamp, so the control
                        // read as dead.
                        PhoneDiagLog.appendRaw("kind=check-connection")
                        connectionCheck = CHECK_CONNECTION_RUNNING
                        shellScope.launch {
                            val probed = withContext(Dispatchers.IO) {
                                runCatching { container.controller.probePlStatus() }.getOrNull()
                            }
                            val reachable = probed is HarnessPlStatus.Reachable
                            PhoneDiagLog.appendRaw(
                                "kind=check-connection result=${if (reachable) "reached" else "unreached"}",
                            )
                            // ⚠ The address is named only when a dial was actually attempted and
                            // failed; a missing credential or identity keeps the plain words.
                            connectionCheck = checkConnectionResult(probed)
                            statusViewModel.refresh()
                        }
                    },
                    onForgetJournal = { unpairFrom(false) },
                    onUnpairThisDevice = { unpairFrom(true) },
                    onDeviceChoice = ::openDeviceChoice,
                    onDashboardLock = { dashboardLock.settingsOpen = true },
                    onJournalRest = { restJournal(dashboardPairing) },
                    onJournalLeave = {
                        // The window went to one side with something else in front: that is closing it.
                        journalOpen = false
                        keyedViewer = null
                        clearNoticeOnClose()
                        afterJournal(keyed = dashboardViewer != null)
                    },
                    onBackAtHome = { afterJournal(keyed = dashboardViewer != null) },
                    onCloseJournal = closeJournalFromUser,
                ),
                settingsState = PhoneSettingsShellState(
                    hapticsEnabled = hapticsEnabled,
                    journalNotificationRow = journalNotificationRow,
                    journalPushOn = journalPushOn,
                    journalDeliveredBy = journalDeliveredBy,
                    notificationTestFailed = notificationTestFailed,
                    notificationTestSent = notificationTestSent,
                    appNotificationsAllowed = appNotificationsAllowed,
                    journalChannelBlocked = journalChannelBlocked,
                    noticeTablet = noticeDeviceIsTablet(LocalConfiguration.current.smallestScreenWidthDp),
                    problemReports = problemReports.map { it.savedAt },
                ),
                settingsActions = PhoneSettingsShellActions(
                    onHapticsChanged = { enabled ->
                        hapticsEnabled = enabled
                        hapticsStore.edit().putBoolean("haptics-enabled", enabled).apply()
                    },
                    onChooseJournalDeliveryApp = { if (canUsePush()) pickJournalDistributor(canUsePush) },
                    onJournalPushChange = { on -> if (canUsePush()) setJournalPush(on, canUsePush) },
                    onOpenNotificationSettings = {
                        startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                        )
                    },
                    onSendTestNotification = {
                        if (canUsePush() && !noticeTestInFlight) {
                            noticeTestInFlight = true
                            val requestEpoch = ++noticeTestEpoch
                            noticeTestInFlightEpoch = requestEpoch
                            val requestScope = currentNoticeScope()
                            notificationTestSent = false
                            notificationTestFailed = false
                            noticeTestJob = shellScope.launch {
                                try {
                                    val probe = withContext(Dispatchers.IO) {
                                        PhoneJournalTestHooks.noticeProbeOverride?.invoke() ?: probePairedNotice(stores)
                                    }
                                    recordNoticeProbeSupport(requestScope, probe)
                                    if (canUsePush() && requestScope.isNotEmpty() &&
                                        noticeTestEpoch == requestEpoch &&
                                        currentNoticeScope() == requestScope &&
                                        journalPushOn
                                    ) {
                                        when (pairedNoticeTestPlan(probe)) {
                                            PairedNoticeTestPlan.PairedPost -> {
                                                val ok = withContext(Dispatchers.IO) {
                                                    PhoneJournalTestHooks.pairedNoticeTestOverride?.invoke()
                                                        ?: postPairedNoticeTest(stores)
                                                }
                                                if (noticeTestEpoch == requestEpoch &&
                                                    currentNoticeScope() == requestScope &&
                                                    journalPushOn
                                                ) {
                                                    val note = noticeTestNoteAfterPost(ok)
                                                    notificationTestSent = note.sent
                                                    notificationTestFailed = note.failed
                                                }
                                            }
                                            PairedNoticeTestPlan.LegacyLocalTest -> {
                                                readNoticePosture()
                                                val posted = if (appNotificationsAllowed && !journalChannelBlocked) {
                                                    PhoneJournalTestHooks.localNoticeTestOverride?.invoke()
                                                        ?: JournalPushPoster(this@PhoneShellActivity).postLocalTest()
                                                } else {
                                                    false
                                                }
                                                if (noticeTestEpoch == requestEpoch &&
                                                    currentNoticeScope() == requestScope &&
                                                    journalPushOn
                                                ) {
                                                    notificationTestSent = false
                                                    notificationTestFailed = !posted
                                                }
                                            }
                                            PairedNoticeTestPlan.Fail -> {
                                                notificationTestSent = false
                                                notificationTestFailed = true
                                            }
                                        }
                                    }
                                } finally {
                                    if (noticeTestInFlightEpoch == requestEpoch) {
                                        noticeTestInFlight = false
                                    }
                                }
                                readNoticePosture()
                            }
                        }
                    },
                    onReportProblem = {
                        val facts = aboutFacts
                        runCatching {
                            startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse(
                                        supportReportUrl(
                                            version = facts.versionName,
                                            build = facts.build,
                                            osVersion = facts.osVersion,
                                            state = supportState(phoneDefaultDetailStatusOf(statusState)),
                                            about = aboutBlock,
                                        ),
                                    ),
                                ),
                            )
                        }
                    },
                    onSaveProblemReport = {
                        val facts = aboutFacts
                        val body = supportReportFields(
                            version = facts.versionName,
                            build = facts.build,
                            osVersion = facts.osVersion,
                            state = supportState(phoneDefaultDetailStatusOf(statusState)),
                            about = aboutBlock,
                            addresses = journalFacts.address.takeUnless { it == phoneText("android.ownerfacts.line") },
                        )
                        runCatching { problemReportStore.save(body) }
                            .onSuccess { problemReports = it }
                    },
                    onCopyAbout = { text ->
                        runCatching {
                            getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                                clipboard.setPrimaryClip(ClipData.newPlainText(phoneText("android.phone.about"), text))
                                true
                            } ?: false
                        }.getOrDefault(false)
                    },
                    onAboutOpened = { aboutSnapshotEpoch++ },
                    loadEventLog = loadEventLog,
                ),
                navigation = PhoneNavigationInputs(
                    initial = capture.stack,
                    incomingDetail = incomingDetail,
                    incomingClosesJournal = incomingDetail?.first == routeOverJournal,
                    incomingStatusOpen = incomingStatusOpen,
                    initialShelfOpen = capture.shelfOpen,
                    initialStatusOpen = capture.statusOpen,
                    technicalDetailsRequest = technicalDetailsRequest,
                    captureWidthDp = capture.windowWidthDp,
                    onVisibilityChanged = { visibility ->
                        screenVisibility = visibility
                        lastScreenVisibilityForTest = visibility
                    },
                ),
                modifier = if (pairingOpen) Modifier.clearAndSetSemantics {} else Modifier,
                journal = journalSlot,
            )
            }
            if (pairingOpen) {
                PhoneTheme {
                CompositionLocalProvider(
                    LocalPairingCreate provides { installPickerOpen = true },
                    LocalWaitingCount provides mergedStatus?.waitingCount,
                ) {
                if (panel != null) {
                    PhoneApprovalSheet(
                        panel = panel,
                        waiting = snapshot?.status?.waitingForApproval()?.takeUnless {
                            panel.outcome is app.solstone.platform.identity.file.KeyedSetup.Offline && !mayForget
                        },
                        dismiss = { pairingViewModel.dispatch(PhonePairingEvent.Dismiss, container.controller, stores) },
                        choose = { choice ->
                            val act = { approval.act(stores, panel, choice, pairingViewModel::newLinkEntry) }
                            if (choice != PhoneApproval.Action.Forget) act()
                            else if (mayForget) dashboardLock.confirmRemoval(
                                { removalAllowed() && approval.panel === panel &&
                                    journal?.observed?.value === KeyedJournal.Empty },
                                act,
                            )
                        },
                    )
                } else PhonePairingOverlay(
                    state = pairingViewModel.pairingState,
                    cameraAsk = pairingViewModel.cameraAsk,
                    hasCamera = hasCameraPermission,
                    onAskForCamera = {
                        pairingViewModel.cameraAsk = CameraAsk.Awaiting
                        container.onScannerNeedsCamera()
                        requestPermissions(arrayOf(android.Manifest.permission.CAMERA), CAMERA_FOR_SCAN_REQUEST)
                    },
                    onScannerNeedsCamera = {
                        container.onScannerNeedsCamera()
                    },
                    dispatch = { event ->
                        pairingViewModel.dispatch(event, container.controller, stores)
                    },
                    controller = container.controller,
                    stores = stores,
                    pairingViewModel = pairingViewModel,
                )
                }
                }
            }
            }
            if (installPickerOpen) {
                PhoneTheme {
                    JournalInstallPicker(
                        dismiss = { installPickerOpen = false },
                        launch = { intent ->
                            if (installPickerOpen) startActivity(intent)
                        },
                    )
                }
            }
            if (invalidJournalLink) {
                PhoneTheme {
                    AlertDialog(
                        onDismissRequest = { invalidJournalLink = false },
                        title = { Text(phoneText("android.shellactivity.journallinkisnt")) },
                        text = { Text(phoneText("android.shellactivity.copyfulllinkchat")) },
                        confirmButton = { TextButton(onClick = { invalidJournalLink = false }) { Text(phoneText("android.journal.close")) } },
                    )
                }
            }
            if (inviteSaveFailed) {
                PhoneTheme {
                    AlertDialog(
                        onDismissRequest = { inviteSaveFailed = false },
                        text = { Text(phoneText("android.journal.join.held.save.failed")) },
                        confirmButton = {
                            TextButton(
                                onClick = { inviteSaveFailed = false },
                                modifier = Modifier.testTag("inviteSaveFailureClose"),
                            ) { Text(phoneText("android.journal.close")) }
                        },
                    )
                }
            }
            if (dashboardLock.settingsOpen) PhoneTheme { DashboardDeviceSettings(dashboardLock) }
            val migrationNeedsAnswer = migrationRecord?.stage in setOf(
                PairingMigrationStage.OFFER_NOT_SHOWN,
                PairingMigrationStage.SHOWN_DEFERRED,
                PairingMigrationStage.LISTING,
                PairingMigrationStage.AWAITING_SELECTION,
            )
            if (migrationDialogOpen) {
                val copy = migrationCopy(migrationSurface, migrationSelected?.displayLabel)
                val expected = migrationRecord?.generation
                    ?: (pairingSnapshot as? PairingGraphSnapshot.Committed)?.pairing
                // The theme is applied inside `PhoneShell`, and this dialog is its sibling, like the journal
                // sheet above: without its own theme it drew on Material's stock lavender and purple.
                PhoneTheme {
                    AlertDialog(
                        onDismissRequest = ::deferMigration,
                        title = { Text(copy.title) },
                        text = {
                            Column {
                                copy.body?.let { Text(it) }
                                if (!migrationBusy && !migrationStoreUnavailable &&
                                    migrationSurface == MigrationSurface.OFFER && migrationNeedsAnswer
                                ) {
                                    TextButton(onClick = {
                                        val generation = expected ?: return@TextButton
                                        migrationListing = null
                                        performMigration(MigrationSurface.PREPARING) { it.listClients(generation) }
                                    }) { Text(phoneText("android.migration.choose.device")) }
                                }
                                if (!migrationBusy && !migrationStoreUnavailable &&
                                    migrationSurface in setOf(MigrationSurface.PICKER, MigrationSurface.PICKER_EMPTY)
                                ) {
                                    val clients = migrationListing?.clients.orEmpty()
                                    if (clients.isNotEmpty()) {
                                        val nowEpochMs = remember(migrationListing) { System.currentTimeMillis() }
                                        PhoneMigrationDeviceList(
                                            clients = clients,
                                            nowEpochMs = nowEpochMs,
                                            onSelect = { client ->
                                                val listing = migrationListing ?: return@PhoneMigrationDeviceList
                                                migrationSelected = client
                                                performMigration(MigrationSurface.PREPARING) { it.selectTarget(listing, client.cid) }
                                            },
                                        )
                                    }
                                }
                                if (migrationSurface == MigrationSurface.TARGET_UNAVAILABLE &&
                                    !migrationBusy && !migrationStoreUnavailable
                                ) {
                                    TextButton(onClick = {
                                        val generation = expected ?: return@TextButton
                                        performMigration(MigrationSurface.PREPARING) { it.listClients(generation) }
                                    }) { Text(phoneText("android.migration.choose.device")) }
                                }
                            }
                        },
                        confirmButton = {
                            when {
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.OFFER && migrationNeedsAnswer ->
                                    TextButton(onClick = {
                                        expected?.let { generation ->
                                            performMigration(MigrationSurface.DECIDING) { it.keepBoth(generation) }
                                        }
                                    }) { Text(phoneText("android.phone.keep.both")) }
                                    !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.PICKER_EMPTY ->
                                    TextButton(onClick = {
                                        expected?.let { generation ->
                                            performMigration(MigrationSurface.DECIDING) { it.keepBoth(generation) }
                                        }
                                    }) { Text(phoneText("android.phone.keep.both")) }
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.CONFIRM ->
                                    TextButton(onClick = {
                                        val listing = migrationListing
                                        val selected = migrationSelected
                                        if (listing != null && selected != null) {
                                            migrationSelected = null
                                            performMigration(MigrationSurface.DECIDING) {
                                                it.replaceSelected(listing, selected.cid, nativeConfirmed = true)
                                            }
                                        }
                                    }) { Text(phoneText("android.phone.replace.device")) }
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.CHECKING ->
                                    TextButton(onClick = {
                                        migrationRecord?.let { record ->
                                            performMigration(MigrationSurface.CHECKING) { it.resume(record.generation) }
                                        }
                                    }) { Text(phoneText("android.migration.check.again")) }
                                !migrationBusy && !migrationStoreUnavailable &&
                                    migrationSurface in setOf(MigrationSurface.OFFLINE, MigrationSurface.LIST_UNAVAILABLE) ->
                                    TextButton(onClick = {
                                        expected?.let { generation ->
                                            performMigration(MigrationSurface.PREPARING) { it.listClients(generation) }
                                        }
                                    }) { Text(phoneText("android.migration.try.again")) }
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.UNSUPPORTED ->
                                    TextButton(onClick = {
                                        expected?.let { generation ->
                                            performMigration(MigrationSurface.PREPARING) { it.retryUnsupported(generation) }
                                        }
                                    }) { Text(phoneText("android.migration.try.again")) }
                                !migrationBusy && migrationSurface in setOf(MigrationSurface.STORAGE, MigrationSurface.REFUSED) ->
                                    TextButton(onClick = {
                                        migrationDialogOpen = false
                                        technicalDetailsRequest += 1
                                    }) { Text(phoneText("android.migration.technical.details")) }
                                !migrationBusy && migrationSurface == MigrationSurface.KEY_REFUSED ->
                                    TextButton(onClick = {
                                        migrationDialogOpen = false
                                        pairingViewModel.dispatch(PhonePairingEvent.OpenScan, container.controller, stores)
                                    }) { Text(phoneText("android.migration.pair.again")) }
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.TARGET_UNAVAILABLE ->
                                    TextButton(onClick = {
                                        expected?.let { generation -> performMigration(MigrationSurface.DECIDING) { it.keepBoth(generation) } }
                                    }) { Text(phoneText("android.phone.keep.both")) }
                            }
                        },
                        dismissButton = {
                            when {
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.OFFER && migrationNeedsAnswer ->
                                    TextButton(onClick = ::deferMigration) { Text(phoneText("android.phone.not.now")) }
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface in setOf(
                                    MigrationSurface.PICKER,
                                    MigrationSurface.PICKER_EMPTY,
                                    MigrationSurface.CONFIRM,
                                    MigrationSurface.PREPARING,
                                ) -> TextButton(onClick = ::deferMigration) { Text(phoneText("android.phone.cancel")) }
                                !migrationBusy && !migrationStoreUnavailable && migrationSurface == MigrationSurface.TARGET_UNAVAILABLE ->
                                    TextButton(onClick = ::deferMigration) { Text(phoneText("android.phone.not.now")) }
                            }
                        },
                    )
                }
            }
        }
    }

    /** The event-log word for a pairing snapshot. */
    private fun pairingDiagState(snapshot: PairingGraphSnapshot): String =
        when (snapshot) {
            is PairingGraphSnapshot.Committed -> "paired"
            else -> "none"
        }

    /**
     * What has to change before a pairing is worth a line in the event log.
     *
     * ⛔ Not the state word. The publisher republishes on every revision bump, so a log keyed on
     * `paired` / `none` would be noise — but pairing a *second* journal over the first swaps the
     * home in place with no intermediate absent state, so keying on the word alone wrote nothing
     * at all for the one flow the same pane offers (`pair a new journal`). The generation is what
     * actually moves: it is the journal's instance plus this device's own certificate.
     */
    private fun pairingDiagKey(snapshot: PairingGraphSnapshot): String =
        when (snapshot) {
            is PairingGraphSnapshot.Committed ->
                "paired:${snapshot.pairing.instanceId}:${snapshot.pairing.clientCertFingerprint}"
            else -> "none"
        }


    /**
     * Where a design capture asked the shell to open, or home.
     *
     * A design pass has to look at every surface, and reaching one by synthetic taps lands on the
     * wrong surface silently rather than failing — so the capture names the surface and the shell
     * opens it. Debuggable builds only: [captureSurfaceFromIntent] returns [CaptureSurface.Home]
     * unconditionally in a release build, so the launcher activity's exported intent surface is
     * unchanged for a shipped APK.
     */
    private data class CaptureSurface(
        val stack: PhoneRouteStack = PhoneRouteStack.Empty,
        val shelfOpen: Boolean = false,
        val statusOpen: Boolean = false,
        val capturedStatusState: LoadState<PhoneStatusSnapshot>? = null,
        val windowWidthDp: Int? = null,
    ) {
        companion object {
            val Home = CaptureSurface()
        }
    }

    private fun captureSurfaceFromIntent(): CaptureSurface {
        val extras = intent?.extras
        val fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val openStatusExtra = !fromHistory && extras?.getBoolean(EXTRA_OPEN_STATUS, false) == true
        val phoneRouteStack = if (fromHistory) {
            null
        } else {
            extras?.getString(EXTRA_PHONE_ROUTE)
                ?.let(::decodePhoneRoute)
                ?.let(PhoneRouteStack.Empty::showInDetail)
        }

        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            return CaptureSurface(
                stack = phoneRouteStack ?: PhoneRouteStack.Empty,
                statusOpen = openStatusExtra,
            )
        }
        if (extras == null) return CaptureSurface.Home
        val shelfOpen = extras.getBoolean(EXTRA_CAPTURE_SHELF, false)
        val statusOpen = openStatusExtra || extras.getBoolean(EXTRA_CAPTURE_STATUS, false)
        val capturedStatusState = resolvePhoneStatusCapture(
            raw = extras.getString(EXTRA_CAPTURE_DEFAULT_DETAIL_STATUS),
            debuggable = debuggable,
        )
        val windowWidthDp = resolvePhoneCaptureWidthDp(
            raw = extras.getString(EXTRA_CAPTURE_WINDOW_WIDTH),
            debuggable = debuggable,
        )
        val stack = phoneRouteStack
            ?: extras.getString(EXTRA_CAPTURE_ROUTE)
                ?.let(::decodePhoneRoute)
                ?.let(PhoneRouteStack.Empty::showInDetail)
            ?: PhoneRouteStack.Empty
        return CaptureSurface(
            stack = stack,
            shelfOpen = shelfOpen,
            statusOpen = statusOpen,
            capturedStatusState = capturedStatusState,
            windowWidthDp = windowWidthDp,
        )
    }


    /**
     * The installed version, read from the package rather than a generated constant so the shelf
     * footer does not depend on build-config generation being enabled for this module.
     */
    private val appVersion: String by lazy {
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrNull()
            .orEmpty()
    }

    /**
     * Ask for **one source's** permission, and nothing else.
     *
     * 🔴 This replaced a single `requestPermissions(phoneSpec.permissions(…))` that asked for every
     * declared type from whichever source screen the owner was on — four sequential system dialogs
     * from one tap, and a result that could not be attributed to the source the owner had asked
     * for. ⛔ Do not reintroduce the bundle: attribution is what makes an affirmative grant an
     * expression of the owner's wish for *that* source.
     *
     * ⚠ Notifications is deliberately not in here. It is not a source permission, and it now gets
     * its own moment at first intake start ([requestNotificationsOnce]) so each dialog has a cause
     * the owner can see.
     */
    private fun priorWishFor(sourceId: String): PriorSourceWish =
        intake.priorWishFor(container, sourceId)

    private fun routePermissionRequest(sourceId: String, prior: PriorSourceWish) {
        val permissions = container.sources.requiredPermissions(sourceId)
        if (permissions.isEmpty()) return
        val granted = permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        val previouslyRequested = intake.permissionRequests.wasRequested(sourceId)
        val shouldShowRationale = permissions.any { shouldShowRequestPermissionRationale(it) }
        val route = capturePermissionRoute(
            granted = granted,
            previouslyRequested = previouslyRequested,
            shouldShowRationale = shouldShowRationale,
        )
        when (route) {
            CapturePermissionRoute.AlreadyGranted -> {
                requestNotificationsOnce()
            }
            CapturePermissionRoute.RequestDialog -> {
                intake.permissionRequests.recordAwaiting(sourceId, prior)
                intake.permissionRequests.recordRequested(sourceId)
                container.sources.setPermissionRequestInFlight(sourceId)
                requestPermissions(permissions.toTypedArray(), PERMISSION_REQUEST)
            }
            CapturePermissionRoute.OpenAppSettings -> {
                intake.permissionRequests.recordAwaiting(sourceId, prior)
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null),
                    ),
                )
            }
        }
    }

    internal fun onSourceWish(sourceId: String, wish: SourceWish) {
        if (sourceId == "obsidian") {
            if (wish == SourceWish.On) enableObsidian() else ObsidianRuntimes.current?.turnOff()
            return
        }
        if (sourceId == "screenshots") {
            if (wish == SourceWish.On) openScreenshots() else ScreenshotsRuntimes.current?.turnOff()
            return
        }
        intake.onSourceWish(
            sourceId = sourceId,
            wish = wish,
            container = container,
            saveWish = { id, w -> sourcesViewModel.setWish(id, w) },
            checkPermissionsGranted = { perms ->
                perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
            },
            onAskPermission = { id, prior -> routePermissionRequest(id, prior) },
            onAfterBegin = { requestNotificationsOnce() },
        )
        if (wish == SourceWish.Off && sourceId == "audio") {
            sourcesViewModel.refresh()
        }
    }

    /**
     * Ask for the ongoing notification, once, when intake first starts.
     *
     * ⚠ Denial does not break intake — capture runs and the system privacy indicator still shows;
     * what is lost is the shade surface. So this never blocks and never re-asks: the shelf's
     * `notifications` row is the durable route back. ⚠ *Never re-asks* is a claim about
     * [NotificationPromptStore], not about this method — the flag it reads outlives the process,
     * which is what makes the word true.
     */
    private fun requestNotificationsOnce() {
        val ask = shouldAskForNotifications(
            sdkInt = Build.VERSION.SDK_INT,
            anySourceWishedOn = container.sources.snapshot().sources.any { it.wish == SourceWish.On },
            alreadyAsked = notificationPrompt.wasAsked(),
            alreadyGranted = container.controller.refreshPermissions().notificationsGranted,
        )
        if (!ask) return
        notificationPrompt.recordAsked()
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS_REQUEST)
    }

    override fun onPause() {
        if (::dashboardLock.isInitialized) dashboardLock.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::dashboardLock.isInitialized) dashboardLock.onResume()
        NoticeLiveBridge.onResume?.invoke()
        if (ageHeld) return
        PhoneShortcuts.refresh(this)
        val keyedHostOverride = PhoneJournalTestHooks.keyedBrowserHostOverride
        if (keyedHostOverride != null) {
            keyedHostOverride.reconnectIfConfirmed()
        } else if (::pairingViewModel.isInitialized && ::stores.isInitialized) {
            pairingViewModel.approval?.reconnectIfConfirmed(stores)
        }
        (application as PhoneApplication).sharedSources.refresh(detail = false)
        (application as PhoneApplication).sourcesCatalog.refresh(force = false)
        hasCameraPermission = hasCamera()
        // Android always delivers onRequestPermissionsResult before onResume when a permission
        // request completes. If photoLocationRequestInFlight is still true here, the system dialog
        // was abandoned without a callback, so clear the lock and orphaned action rather than
        // wedging Confirm / Opt-In permanently.
        if (photoLocationRequestInFlight) {
            photoLocationRequestInFlight = false
            pendingPhotoLocationAction = null
        }
        refreshPhotoLocationState(notifyFoldersOnGrant = true)
        migrationRefreshEpoch += 1
        // ⚠ A capture permission the owner allowed in system Settings is an affirmative grant, and
        // no in-app callback fires for it. Returning here is the event, so this is where it is
        // observed. ⛔ Not inside `refreshPermissions()` — that is a query a dozen internal paths
        // call — and ⛔ not inline: it writes a file and can start an engine.
        container.onOwnerResumed()
        playServicesAvailabilityCache.invalidate()
        refreshIntake()
        triggerImportReconciliation()
        if (::statusHost.isInitialized) statusHost.onResume()
        ObserverNotification.ensureChannel(this)
        readNoticePosture()
        captureOwnerToken = container.captureAuthority.acquire()
        mainHandler.post(startWhenReady)
        pushFactsExecutor?.execute {
            refreshJournalPush(stores.pushDeliveryState, repair = true)
        }
    }

    override fun onDestroy() {
        if (::dashboardLock.isInitialized) dashboardLock.close()
        (application as? PhoneApplication)?.let { if (it.homeForTiles === this) it.homeForTiles = null }
        super.onDestroy()
        importProgressListener?.let {
            ImportCustodyStore.removeProgressListener(it)
        }
        importProgressListener = null
        importWork.shutdown()
        if (ageHeld) return
        pushFactsStopped = true
        pushDeliveryUnsubscribe?.invoke()
        pushFactsExecutor?.shutdown()
    }

    private fun readNoticePosture() {
        val manager = getSystemService(NotificationManager::class.java)
        val permitted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val appEnabled = if (Build.VERSION.SDK_INT >= 24) {
            manager?.areNotificationsEnabled() == true
        } else {
            true
        }
        appNotificationsAllowed = noticeAppNotificationsAllowed(permitted, manager != null, appEnabled)
        val importance = if (Build.VERSION.SDK_INT >= 26) {
            manager?.getNotificationChannel(JournalPushPoster.CHANNEL_ID)?.importance
        } else {
            null
        }
        journalChannelBlocked = journalChannelMuted(importance)
    }

    private fun refreshJournalPush(state: PushDeliveryState, repair: Boolean) {
        if (pushFactsStopped) return
        val effectiveState = PhoneJournalTestHooks.journalPushStateOverride?.invoke() ?: state

        val ownPackage = packageName
        val manager = getSystemService(NotificationManager::class.java)
        val postNotificationsGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val appNotificationsEnabled = if (Build.VERSION.SDK_INT >= 24) {
            manager?.areNotificationsEnabled() == true
        } else {
            true
        }
        val notificationsAllowed = noticeAppNotificationsAllowed(
            postNotificationsGranted,
            manager != null,
            appNotificationsEnabled,
        )
        val journalChannelBlocked = journalChannelMuted(
            if (Build.VERSION.SDK_INT >= 26) {
                manager?.getNotificationChannel(JournalPushPoster.CHANNEL_ID)?.importance
            } else {
                null
            },
        )

        val paired = displayedSnapshot() is PairingGraphSnapshot.Committed ||
            (PhoneJournalTestHooks.pairingSnapshotOverride == null && stores.pushPairingGeneration(allowBlocking = true) != null)
        val distributorPackages: Set<String>? = if (paired) {
            runCatching { UnifiedPush.getDistributors(applicationContext).toSet() }.getOrNull()
        } else {
            null
        }

        var appLabel: String? = null
        var stopped: Boolean? = null
        if (effectiveState is PushDeliveryState.WaitingForDelivery && effectiveState.unanswered && effectiveState.distributorPackage != ownPackage) {
            val targetPackage = effectiveState.distributorPackage
            try {
                val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getApplicationInfo(targetPackage, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getApplicationInfo(targetPackage, 0)
                }
                stopped = (appInfo.flags and ApplicationInfo.FLAG_STOPPED) != 0
                val label = appInfo.loadLabel(packageManager).toString().trim()
                appLabel = if (label.isBlank()) targetPackage else label
            } catch (_: Throwable) {
                appLabel = null
                stopped = null
            }
        }

        val coreRow = journalNotificationRow(
            state = effectiveState,
            notificationsAllowed = notificationsAllowed,
            journalChannelBlocked = journalChannelBlocked,
            distributorPackages = distributorPackages,
            ownPackage = ownPackage,
            appLabel = appLabel,
            stopped = stopped,
        )
        val phoneRow: PhoneJournalNotificationRow? = when (coreRow) {
            JournalNotificationRow.On -> PhoneJournalNotificationRow.On
            JournalNotificationRow.NeedsDeliveryApp -> PhoneJournalNotificationRow.NeedsDeliveryApp
            JournalNotificationRow.ChooseDeliveryApp -> PhoneJournalNotificationRow.ChooseDeliveryApp
            JournalNotificationRow.InsecureAddress -> PhoneJournalNotificationRow.InsecureAddress
            is JournalNotificationRow.DeliveryAppStopped -> PhoneJournalNotificationRow.DeliveryAppStopped(coreRow.appName)
            null -> null
        }
        val ownerOn = stores.journalPushOn
        // The delivery app is named only when the owner has a choice to make: two or more on this phone.
        val deliveredBy: String? = if (ownerOn && distributorPackages != null && distributorPackages.size >= 2) {
            val current = runCatching { UnifiedPush.getAckDistributor(applicationContext) }.getOrNull()
                ?: runCatching { UnifiedPush.getSavedDistributor(applicationContext) }.getOrNull()
            when {
                current == null -> null
                current == ownPackage -> EMBEDDED_DISTRIBUTOR_LABEL
                else -> runCatching {
                    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        packageManager.getApplicationInfo(current, PackageManager.ApplicationInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getApplicationInfo(current, 0)
                    }
                    info.loadLabel(packageManager).toString().trim().ifBlank { current }
                }.getOrNull()
            }
        } else {
            null
        }
        mainHandler.post {
            if (!pushFactsStopped) {
                journalNotificationRow = phoneRow
                journalPushOn = ownerOn
                journalDeliveredBy = deliveredBy
                this@PhoneShellActivity.appNotificationsAllowed = notificationsAllowed
                this@PhoneShellActivity.journalChannelBlocked = journalChannelBlocked
            }
        }

        if (repair) {
            val nowMillis = System.currentTimeMillis()
            if (paired && distributorPackages != null) {
                val decision = journalPushRepair(
                    pushRegistration = ownerOn,
                    pairingCommitted = true,
                    state = effectiveState,
                    nowMillis = nowMillis,
                    memory = repairMemory,
                    ownPackage = ownPackage,
                    readDistributors = { distributorPackages },
                    stopped = { pkg ->
                        if (pkg == (effectiveState as? PushDeliveryState.WaitingForDelivery)?.distributorPackage) stopped else null
                    },
                )
                repairMemory = decision.memory
                when (decision.action) {
                    JournalPushRepairAction.None -> {}
                    JournalPushRepairAction.Enqueue -> {
                        // enqueueNow can drop this request.
                        SyncScheduler.enqueueNow(applicationContext, phoneSpec.stream)
                    }
                    JournalPushRepairAction.Reregister -> {
                        stores.pushRegistration?.reregister()
                    }
                }
            } else if (!paired) {
                val decision = journalPushRepair(
                    pushRegistration = true,
                    pairingCommitted = false,
                    state = effectiveState,
                    nowMillis = nowMillis,
                    memory = repairMemory,
                    ownPackage = ownPackage,
                    readDistributors = { error("distributors") },
                    stopped = { error("stopped") },
                )
                repairMemory = decision.memory
            }
        }
    }

    private fun setJournalPush(on: Boolean, current: () -> Boolean) {
        val priorNote = NoticeTestNote(notificationTestSent, notificationTestFailed)
        resetNoticeTestState()
        val note = noticeTestNoteAfterPairedSwitch(on, priorNote)
        notificationTestSent = note.sent
        notificationTestFailed = note.failed
        journalPushOn = on
        if (!on) journalDeliveredBy = null
        pushFactsExecutor?.execute { if (current()) stores.setJournalPushOn(on) }
        val needsPermission = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (on && needsPermission) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS_REQUEST)
        }
    }

    private fun pickJournalDistributor(current: () -> Boolean) {
        val executor = pushFactsExecutor ?: return
        UnifiedPush.tryPickDistributor(this) { success ->
            executor.execute {
                if (!current()) return@execute
                val saved = if (success) UnifiedPush.getSavedDistributor(applicationContext) else null
                when (val action = journalPushPickerResult(success, saved)) {
                    is JournalPushPickerAction.StorePick ->
                        stores.pushRegistration?.onUserPickedDistributor(action.packageName)
                    JournalPushPickerAction.Enqueue -> {
                        // enqueueNow can drop this request.
                        SyncScheduler.enqueueNow(applicationContext, phoneSpec.stream)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (ageHeld) return
        if (::dashboardLock.isInitialized) dashboardLock.onStart()
        webTiles().onShellStarted()
        container.onOwnerForeground(true, PhoneShellActivity::class.java.name)
        (application as? PhoneApplication)?.tilePins?.setForeground(true)
        (application as? PhoneApplication)?.addStatusListener(statusListener)
        (application as? PhoneApplication)?.addStoreRecoveryListener(storeRecoveryListener)
        if (::statusHost.isInitialized) statusHost.onStart()
        if (!passiveRuntimesAttached) {
            attachPassiveSourceRuntimes()
        }
        NoticeLiveBridge.setForeground(true)
    }

    private fun attachPassiveSourceRuntimes() {
        attachCalendarUi()
        attachObsidianUi()
        attachScreenshotsUi()
        attachFoldersUi()
        ObsidianRuntimes.current?.onForeground(true)
        ScreenshotsRuntimes.current?.onForeground(true)
        FoldersRuntimes.current?.onForeground(true)
        passiveRuntimesAttached = true
    }

    private fun requestCalendarPermission() {
        requestPermissions(arrayOf(android.Manifest.permission.READ_CALENDAR), CALENDAR_PERMISSION_REQUEST)
    }

    private fun attachCalendarUi() {
        val session = CalendarRuntimes.current ?: return
        fun publish() {
            calendarPaneState = session.ui.toPane()
        }
        publish()
        session.setOnChanged { mainHandler.post { publish() } }
    }

    private fun CalendarUiState.toPane() =
        PhoneCalendarPaneState(
            permissionGranted = permissionGranted,
            rows = rows.map {
                PhoneCalendarRow(
                    id = it.id,
                    name = it.name,
                    selected = it.selected,
                    count = it.count,
                )
            },
            history = history,
            countValue = countValue,
            confirmEnabled = confirmEnabled,
            importing = importing,
            importCompleted = importCompleted,
            importTotal = importTotal,
            lastSuccessAt = lastSuccessAt,
            readFailed = readFailed,
            emptyCalendars = emptyCalendars,
            countStatus = countStatus,
            spanLabel = spanLabel,
            resume = resume,
            enabled = enabled,
        )

    override fun onStop() {
        super.onStop()
        if (::dashboardLock.isInitialized) dashboardLock.onStop()
        if (ageHeld) {
            if (!isChangingConfigurations && !recreatingForAgeClear) {
                (application as? PhoneApplication)?.clearPendingShortcutGlow()
            }
            return
        }
        if (!isChangingConfigurations) {
            (application as? PhoneApplication)?.clearPendingShortcutGlow()
            // What was waiting for the open tile to go isn't what the owner comes back for.
            if (afterTile != null) {
                afterTile = null
                sideTile = null
            }
            webTiles().onShellStopped()
        }
        (application as? PhoneApplication)?.tilePins?.setForeground(false)
        if (!isChangingConfigurations) container.onOwnerForeground(false, PhoneShellActivity::class.java.name)
        (application as? PhoneApplication)?.removeStatusListener(statusListener)
        (application as? PhoneApplication)?.removeStoreRecoveryListener(storeRecoveryListener)
        passiveRuntimesAttached = false
        CalendarRuntimes.current?.setOnChanged {}
        ObsidianRuntimes.current?.setListener {}
        ScreenshotsRuntimes.current?.setListener {}
        FoldersRuntimes.current?.setListener {}
        if (!isChangingConfigurations) ObsidianRuntimes.current?.onForeground(false)
        if (!isChangingConfigurations) ScreenshotsRuntimes.current?.onForeground(false)
        if (!isChangingConfigurations) FoldersRuntimes.current?.onForeground(false)
        if (!isChangingConfigurations) NoticeLiveBridge.setForeground(false)
        connectionCheck = null
        mainHandler.removeCallbacks(startWhenReady)
        if (!container.captureAuthority.isCurrent(captureOwnerToken)) return
        container.captureAuthority.release(captureOwnerToken)
    }

    private fun refreshPhotoLocationState(notifyFoldersOnGrant: Boolean) {
        val granted = hasAndroidMediaLocationAccess(this)
        val systemRequested = photoLocationPrompt.wasSystemDialogRequested()
        val requiredPermissions = androidMediaLocationRequestPermissions(Build.VERSION.SDK_INT)
        val rationale = resolvePhotoLocationRationale(
            requiredPermissions = requiredPermissions,
            isPermissionGranted = { permission ->
                checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            },
            shouldShowRationale = { permission ->
                shouldShowRequestPermissionRationale(permission)
            },
        )
        val next = resolvePhotoLocationAccessState(
            sdkInt = Build.VERSION.SDK_INT,
            granted = granted,
            systemDialogRequested = systemRequested,
            shouldShowRationale = rationale,
        )
        photoLocationState = next
        photoLocationPrePromptHandled = photoLocationPrompt.wasPrePromptHandled()
        if (notifyFoldersOnGrant && next == PhotoLocationAccessState.GRANTED) {
            FoldersRuntimes.current?.onMediaLocationAccessChanged()
        }
    }

    private fun executePendingPhotoLocationAction(action: PendingPhotoLocationAction?) {
        when (action) {
            is PendingPhotoLocationAction.ConfirmFolder ->
                FoldersRuntimes.current?.confirm(action.folderId, action.span)
            is PendingPhotoLocationAction.OptInFolderPhotos ->
                FoldersRuntimes.current?.optInFolderPhotos(action.folderId)
            PendingPhotoLocationAction.InlineOnly, null -> Unit
        }
    }

    private fun continuePhotoLocationsPrompt(action: PendingPhotoLocationAction) {
        if (photoLocationRequestInFlight) return
        photoLocationPrompt.recordPrePromptHandled()
        photoLocationPrePromptHandled = true
        val permissions = androidMediaLocationRequestPermissions(Build.VERSION.SDK_INT)
        if (permissions.isEmpty()) {
            executePendingPhotoLocationAction(action)
            return
        }
        photoLocationRequestInFlight = true
        pendingPhotoLocationAction = action
        requestPermissions(permissions, PHOTO_LOCATION_PERMISSION_REQUEST)
    }

    private fun skipPhotoLocationsPrompt(action: PendingPhotoLocationAction) {
        photoLocationPrompt.recordPrePromptHandled()
        photoLocationPrePromptHandled = true
        executePendingPhotoLocationAction(action)
    }

    private fun openPhotoLocationsAppSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                ),
            )
        }
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PHOTO_LOCATION_PERMISSION_REQUEST) {
            val outcome = resolvePhotoLocationPermissionResult(grantResults, pendingPhotoLocationAction)
            photoLocationRequestInFlight = false
            pendingPhotoLocationAction = null
            if (outcome.recordSystemDialogRequested) {
                photoLocationPrompt.recordSystemDialogRequested()
            }
            refreshPhotoLocationState(notifyFoldersOnGrant = true)
            executePendingPhotoLocationAction(outcome.actionToExecute)
            return
        }
        if (requestCode == CALENDAR_PERMISSION_REQUEST) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            CalendarRuntimes.current?.onPermissionResult(granted)
            if (::sourcesViewModel.isInitialized) sourcesViewModel.refresh()
            return
        }
        if (requestCode == CAMERA_FOR_SCAN_REQUEST) {
            pairingViewModel.cameraAsk = CameraAsk.Answered
            container.controller.onPermissionsRequested()
            hasCameraPermission = hasCamera()
            return
        }
        if (requestCode == PERMISSION_REQUEST) {
            // ⛔ Cleared first: the refresh below recomputes every row, and clearing after it would
            // leave one recomposition still reading `setting up` over a settled answer.
            container.sources.setPermissionRequestInFlight(null)
            container.controller.onPermissionsRequested()
            val awaiting = intake.permissionRequests.readAwaiting()
            val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (awaiting != null) {
                val began = intake.onCapturePermissionResult(
                    container = container,
                    sourceId = awaiting.sourceId,
                    priorWish = awaiting.priorWish,
                    allGranted = allGranted,
                    saveWish = { id, wish -> sourcesViewModel.setWish(id, wish) },
                )
                if (!began && !allGranted) {
                    intake.applyEffectiveCapture(ownerTurnedSourceOff = false)
                }
                requestNotificationsOnce()
            }
            sourcesViewModel.refresh()
            statusViewModel.refresh()
        } else if (requestCode == NOTIFICATIONS_REQUEST) {
            container.controller.onPermissionsRequested()
            NoticeLiveBridge.onResume?.invoke()
            sourcesViewModel.refresh()
            statusViewModel.refresh()
        }
    }

    private class AudioOffNoticeDecoratedSourcesReader(
        private val delegate: SourcesReader,
        private val readNotice: () -> app.solstone.core.model.ReasonCode,
    ) : SourcesReader by delegate {
        override fun snapshot(): app.solstone.observer.harness.SourcesReadModel {
            val base = delegate.snapshot()
            return app.solstone.observer.formfactor.phone.presentAudioOffNotice(base, readNotice()) ?: base
        }
    }

    private class PhoneShellViewModelFactory(
        private val sources: SourcesReader,
        private val readStatus: () -> app.solstone.observer.harness.HarnessBacklogStatus,
        private val asyncLoad: AsyncLoad,
        private val awaitingMarkConfirmation: () -> Boolean,
        private val recoveryCompleted: () -> Boolean,
        private val audioAwaitingCustody: () -> Boolean,
        private val gapStatus: () -> app.solstone.observer.formfactor.phone.PhoneGapStatus,
        private val unknownJournals: () -> List<app.solstone.core.pl.UnknownJournalSighting>,
        private val capturedStatusState: LoadState<PhoneStatusSnapshot>?,
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return when {
                modelClass.isAssignableFrom(SourcesViewModel::class.java) -> SourcesViewModel(sources, asyncLoad) as T
                modelClass.isAssignableFrom(PhoneStatusViewModel::class.java) ->
                    PhoneStatusViewModel(
                        read = readStatus,
                        sources = sources,
                        asyncLoad = asyncLoad,
                        awaitingMarkConfirmation = awaitingMarkConfirmation,
                        recoveryCompleted = recoveryCompleted,
                        audioAwaitingCustody = audioAwaitingCustody,
                        gapStatus = gapStatus,
                        unknownJournals = unknownJournals,
                        capturedStatusState = capturedStatusState,
                    ) as T
                else -> throw IllegalArgumentException("unsupported view model ${modelClass.name}")
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_MARK = "app.solstone.observer.phone.EXTRA_OPEN_MARK"
        const val EXTRA_OPEN_STATUS = "app.solstone.observer.phone.EXTRA_OPEN_STATUS"
        /** A tile hands off to the sheet; the path waits in the owner's in-memory slot, never in the intent. */
        const val ACTION_TILE_HANDOFF = "app.solstone.observer.phone.action.TILE_HANDOFF"
        private const val ACTION_TILE_LEFT = "app.solstone.observer.phone.action.TILE_LEFT"
        private const val STATE_TILE_BESIDE = "tile_beside"
        private const val STATE_PENDING_REGRANT_FOLDER = "pending_regrant_folder"
        private const val STATE_HELD_FOLDER_PICK = "held_folder_pick"

        private fun isTileLink(raw: String?): Boolean =
            raw != null && android.net.Uri.parse(raw).let { it.scheme == "solstone" && it.host == "tile" }
        private const val CAMERA_FOR_SCAN_REQUEST = 12
        private const val EXTRA_RETURN_FROM_PAIRING = "app.solstone.return_from_pairing"
        private const val STATE_INITIAL_PAIRING_TASK = "initial_pairing_task"
        private const val STATE_AGE_HELD = "age_held"
        private const val STATE_JOURNAL_OPEN = "journal_open"
        private const val STATE_JOURNAL_MODE = "journal_mode"
        private const val STATE_JOURNAL_PATH = "journal_path"
        private const val STATE_PENDING_SETUP = "pending_setup"
        private const val STATE_PENDING_TILE = "pending_tile"
        private const val STATE_PENDING_JOURNAL_LINK = "pending_journal_link"
        private const val STATE_PENDING_SOCIAL_JOIN = "pending_social_join"
        private const val STATE_PENDING_JOURNAL_ROOT_OPEN = "pending_journal_root_open"
        private const val STATE_INVITE_SAVE_FAILED = "invite_save_failed"
        private const val STATE_INVALID_JOURNAL_LINK = "invalid_journal_link"
        private const val JOURNAL_MODE_NORMAL = "normal"
        private const val JOURNAL_MODE_NORMAL_HELD = "normal_held"
        private const val JOURNAL_MODE_PATH = "path"
        private const val JOURNAL_MODE_SOCIAL_JOIN = "social_join"
        /** The journal's import page, which the import tile's `more imports` opens. */
        const val JOURNAL_IMPORT_PATH = "/app/import/"
        internal var promptedConfirmationThisProcess = false
        const val PERMISSION_REQUEST = 10
        // The embedded distributor delivers through Google Play services.
        val EMBEDDED_DISTRIBUTOR_LABEL get() = phoneText("android.phone.google.play.services")
        const val NOTIFICATIONS_REQUEST = 11
        const val CALENDAR_PERMISSION_REQUEST = 13
        const val PHOTO_LOCATION_PERMISSION_REQUEST = 14
        const val RECOVERY_POLL_INTERVAL_MS = 50L

        /** Route key from [decodePhoneRoute] — e.g. `import`, `add-more`, `sd/audio`. */
        const val EXTRA_CAPTURE_ROUTE = "solstone.design.route"
        const val EXTRA_CAPTURE_SHELF = "solstone.design.shelf"
        const val EXTRA_CAPTURE_STATUS = "solstone.design.status"
        const val EXTRA_CAPTURE_DEFAULT_DETAIL_STATUS = "solstone.design.default-detail-status"
        const val EXTRA_CAPTURE_WINDOW_WIDTH = "solstone.design.window-width"
    }
}

internal suspend fun Lifecycle.everyWhileStarted(periodMs: Long, block: suspend () -> Unit) {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            block()
            kotlinx.coroutines.delay(periodMs)
        }
    }
}

/**
 * Looks for the journal again and again, less often each time, and only while the app is on screen. Nothing
 * recomposes with the screen off, but a wait goes on, and a tablet lies there all night.
 */
internal suspend fun Lifecycle.lookForTheJournalAgain(
    firstMs: Long = 2_000L,
    mostMs: Long = 30_000L,
    look: () -> Unit,
) {
    repeatOnLifecycle(Lifecycle.State.RESUMED) {
        var wait = firstMs
        while (true) {
            kotlinx.coroutines.delay(wait)
            look()
            wait = (wait * 2).coerceAtMost(mostMs)
        }
    }
}

internal suspend fun runKeyedAdmissionLivenessLoop(
    lifecycle: Lifecycle,
    periodMs: Long = 5_000L,
    ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    check: () -> Unit,
) {
    lifecycle.everyWhileStarted(periodMs) {
        withContext(ioDispatcher) {
            runCatching { check() }
        }
    }
}
