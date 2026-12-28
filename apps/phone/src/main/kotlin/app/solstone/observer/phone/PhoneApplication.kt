// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import java.util.concurrent.CopyOnWriteArraySet
import app.solstone.core.diagnostics.DiagEvent
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.sources.SOURCES_WITHOUT_OBSERVER
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.spool.GapNoticeStore
import app.solstone.core.spool.ownerMaterialExists
import app.solstone.core.spool.formatGapTechnicalDetails
import app.solstone.observer.formfactor.phone.PhoneGapLoss
import app.solstone.observer.formfactor.phone.PhoneGapStatus
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.withAdmission
import app.solstone.observer.formfactor.phone.syncGapAlarm
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.platform.identity.file.CommitMarkerStatus
import app.solstone.platform.identity.file.PairingCommitMarker
import java.io.File
import java.time.ZoneId
import app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome
import app.solstone.observer.formfactor.phone.PhoneObserverWidgetModel
import app.solstone.observer.formfactor.phone.phoneStatusSnapshotOf
import app.solstone.observer.formfactor.phone.presentAudioOffNotice
import app.solstone.observer.formfactor.phone.renderPhoneObserverWidget
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourceToggleResult
import app.solstone.observer.harness.WishSaveOutcome
import app.solstone.observer.scaffold.ForegroundSourceActivation
import app.solstone.observer.scaffold.ObserverAppContainer
import app.solstone.observer.scaffold.ObserverApplication
import app.solstone.observer.scaffold.ObserverRuntimeContainer
import app.solstone.observer.scaffold.captureSourceIdentities
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.authorizedPairing
import app.solstone.platform.work.openAuthorizedClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import app.solstone.platform.fgs.captureForegroundTypeForSourceId
import app.solstone.platform.fgs.effectiveCapturePlan
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverForegroundService.ObserverIntakeStartHandler
import app.solstone.platform.fgs.ObserverForegroundService.ObserverWidgetStartHandler
import app.solstone.platform.fgs.ObserverNotification
import app.solstone.platform.fgs.ObserverNotificationDecorator
import app.solstone.platform.fgs.shouldOfferStartAction
import app.solstone.platform.work.DialDiagnostics
import app.solstone.platform.work.SyncWorker

import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneIntakeNotificationModel
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.derivePhoneIntakeNotification
import app.solstone.observer.formfactor.phone.derivePhoneIntakeNotificationCatching
import app.solstone.observer.formfactor.phone.encodePhoneRoute

import app.solstone.platform.calendar.CalendarRuntimes
import app.solstone.platform.calendar.CalendarSession
import app.solstone.platform.tilehost.SolstoneTileHost
import app.solstone.platform.tilehost.TileProcessSupport
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.installPushRegistration
import app.solstone.platform.work.segmentDestination
import app.solstone.platform.work.syncStores

import android.content.pm.PackageManager
import app.solstone.platform.fgs.AndroidPermissionStatusReader
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.WishStoreState
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore

// Access belongs to the app, even while a source is off or its UI has not loaded.
internal fun Context.mayReleaseTree(treeUri: String): Boolean =
    !app.solstone.core.folders.FolderLedgerStore.usesTree(app.solstone.platform.folders.folderLedgerFile(this), treeUri) &&
        !app.solstone.platform.screenshots.usesScreenshotTree(this, treeUri) &&
        !app.solstone.platform.obsidian.usesObsidianTree(this, treeUri)

class PhoneApplication : ObserverApplication(
    phoneSpec,
    syncFailureReporter = { message, throwable ->
        PhoneDiagLog.emit(
            DiagEvent.CaughtException(
                site = "opportunistic-sync-${message.replace(' ', '-')}",
                type = throwable.javaClass.simpleName,
            ),
        )
    },
    gapListener = { kind, source, reason, material ->
        PhoneDiagLog.emit(DiagEvent.GapRow(kind, source, reason, material))
    },
), app.solstone.platform.work.KeyedSyncHost, app.solstone.platform.work.GlowWorkerHost, app.solstone.platform.calendar.CalendarWorkerHost, app.solstone.platform.obsidian.ObsidianWorkerHost, app.solstone.platform.screenshots.ScreenshotsWorkerHost, app.solstone.platform.folders.FoldersWorkerHost {
    override val keyedSyncEnabled: Boolean
        get() = keyedPairingEnabled

    override fun resetKeyedSources(): Boolean {
        if (!keyedSyncEnabled || AgeSignalGate.closed()) return false
        return restartSourcesForNewJournal(stopOnFailure = true) && !AgeSignalGate.closed()
    }

    internal val glow by lazy { PhoneGlow(this) }

    internal fun watchReady(): Boolean {
        if (!BuildConfig.GLOW || AgeSignalGate.closed()) return false
        runtime.container()
        return glow.awaitPairing()
    }

    override fun pendingGlows() =
        if (BuildConfig.GLOW && !AgeSignalGate.closed() && glow.supported.value) glow.delivery.pending() else 0

    override fun glowsHeldForJournal() =
        BuildConfig.GLOW && !AgeSignalGate.closed() && glow.delivery.heldForJournal()

    override fun deliverGlow(
        client: app.solstone.core.pl.PlHttpClient,
        fingerprint: String,
        current: () -> Boolean,
    ): app.solstone.core.observer.GlowResult {
        if (!BuildConfig.GLOW || AgeSignalGate.closed()) return app.solstone.core.observer.GlowResult.CLEAN
        runtime.container()
        return glow.deliver(client, fingerprint, current)
    }

    internal val sharedSources by lazy { phoneSharedSources(this) }
    internal val sourcesCatalog by lazy { phoneSourcesCatalog(this) }
    internal val tilePins by lazy { phoneTilePins(this) }
    internal val webTiles by lazy { phoneWebTiles(this) }
    /** The app's screen while it exists. A tile can open beside Home there. */
    @Volatile internal var homeForTiles: PhoneShellActivity? = null
    internal val homeOrder by lazy { PhoneHomeOrderStore(noBackupFilesDir.resolve("home-order.json")) }

    // ⚠ A source check the system starts in a fresh process brings the whole runtime up, so a closed
    // age gate refuses it here, before anything is created.
    override fun obsidianSessionForWork(): app.solstone.platform.obsidian.ObsidianSession? {
        if (AgeSignalGate.closed()) return null
        runtime.container()
        return app.solstone.platform.obsidian.ObsidianRuntimes.current
    }
    override fun calendarSessionForWork(): CalendarSession? {
        if (AgeSignalGate.closed()) return null
        runtime.container()
        return CalendarRuntimes.current
    }
    override fun screenshotsSessionForWork(): app.solstone.platform.screenshots.ScreenshotSession? {
        if (AgeSignalGate.closed()) return null
        runtime.container()
        return app.solstone.platform.screenshots.ScreenshotsRuntimes.current
    }
    override fun foldersSessionForWork(): app.solstone.platform.folders.FoldersSession? {
        if (AgeSignalGate.closed()) return null
        runtime.container()
        return app.solstone.platform.folders.FoldersRuntimes.current
    }

    private lateinit var widgetCoordinator: PhoneWidgetCoordinator
    private lateinit var widgetStartOutcomes: PhoneWidgetStartOutcomeStore
    private lateinit var audioOffNotices: PhoneAudioOffNoticeStore
    @Volatile private var cachedWidgetModel = emptyWidgetModel()
    @Volatile private var cachedIntakeModel = derivePhoneIntakeNotification(
        snapshot = null,
        fgsLive = false,
        desiredOn = false,
    )
    @Volatile private var inactiveNotificationRequested = false
    @Volatile private var suppressInactiveReplacement = false
    @Volatile internal var sourceReadOverride: ((ObserverRuntimeContainer?) -> SourcesReadModel?)? = null

    private val nextPendingGlowId = AtomicLong(0L)
    private val pendingShortcutGlowState = MutableStateFlow<PendingShortcutGlow?>(null)
    internal val pendingShortcutGlow: StateFlow<PendingShortcutGlow?> = pendingShortcutGlowState.asStateFlow()

    @Volatile private var pendingExternalAudioStartSource: String? = null
    @Volatile private var pendingExternalAudioStartAtMs: Long = 0L

    internal fun armPendingShortcutGlow(typing: Boolean): PendingShortcutGlow {
        val armed = PendingShortcutGlow(
            id = nextPendingGlowId.incrementAndGet(),
            typing = typing,
            armedAtElapsedMs = SystemClock.elapsedRealtime(),
        )
        pendingShortcutGlowState.value = armed
        return armed
    }

    internal fun refreshPendingShortcutGlowClock() {
        val now = SystemClock.elapsedRealtime()
        pendingShortcutGlowState.update { current -> current?.copy(armedAtElapsedMs = now) }
    }

    internal fun clearPendingShortcutGlow(matchingId: Long? = null) {
        pendingShortcutGlowState.update { current -> clearPendingGlow(current, matchingId) }
    }

    internal fun noteExternalAudioStart(source: String) {
        pendingExternalAudioStartAtMs = SystemClock.elapsedRealtime()
        pendingExternalAudioStartSource = source
    }

    private fun takeExternalAudioStartSource(): String {
        val source = pendingExternalAudioStartSource
        val atMs = pendingExternalAudioStartAtMs
        pendingExternalAudioStartSource = null
        return resolveExternalAudioTriggerSource(source, atMs, SystemClock.elapsedRealtime())
    }

    internal fun audioStateForExternal(): ExternalAudioState {
        return ExternalAudioState(
            fgsLive = ObserverForegroundService.heldCaptureForegroundTypes != null,
            micHeld = audioMicHeld(),
            audioWishOn = widgetModel().audioWishOn,
        )
    }

    internal fun hasStoredWidgetStartRefusal(): Boolean =
        ::widgetStartOutcomes.isInitialized && widgetStartOutcomes.read() is PhoneWidgetStartOutcome.Refused

    internal fun hasAudioOffNotice(): Boolean =
        ::audioOffNotices.isInitialized && audioOffNotices.read() != ReasonCode.NONE

    /**
     * Whether glow may ask for [permissions], or send the owner to system settings for them.
     *
     * 🔴 Call it BEFORE the ask, and don't ask on false. Audio and timed photos capture with the same
     * permissions, and a grant with no saved choice reads as a source that was already on. So a source
     * the owner has not chosen either way is saved `Off` first.
     */
    internal fun glowMayAskFor(permissions: Collection<String>): Boolean {
        val settled = runCatching { runtime.container().sources.expressOffBeforeAsking(permissions) }
        if (settled.getOrDefault(false)) return true
        val reason = settled.exceptionOrNull()?.let { "error=${it.javaClass.simpleName}" } ?: "reason=choice_not_saved"
        PhoneDiagLog.appendRaw("kind=glow action=permission_not_asked $reason")
        return false
    }

    internal fun canLaunchGlowDirectly(): Boolean {
        if (!BuildConfig.GLOW || !platformAdmitsGlow(this)) return false
        val peer = glow.peer.value ?: return false
        return glow.ready.value && glow.guided(peer)
    }

    internal fun onAgeGateClosed() {
        clearPendingShortcutGlow()
        PhoneShortcuts.refresh(this)
        notifyTileStateChanged(immediate = true)
    }

    // Active (shade-open) passive Quick Settings tiles register while listening so state,
    // age-gate, and locale/config updates reach them without switching to ACTIVE_TILE mode.
    private val tileStateListeners = CopyOnWriteArraySet<() -> Unit>()

    internal fun addTileStateListener(listener: () -> Unit) {
        tileStateListeners += listener
    }

    internal fun removeTileStateListener(listener: () -> Unit) {
        tileStateListeners -= listener
    }

    internal fun notifyTileStateChanged(immediate: Boolean = false) {
        if (tileStateListeners.isEmpty()) return
        val dispatch = {
            tileStateListeners.forEach { listener ->
                runCatching { listener() }.onFailure { e ->
                    PhoneDiagLog.appendRaw("kind=tile action=listener_failed error=${e.javaClass.simpleName}")
                }
            }
        }
        if (immediate && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            dispatch()
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post(dispatch)
        }
    }

    // The in-app status reads through the same background poll the widget does, so an open screen
    // follows the backlog as it drains instead of holding the count it read when it last resumed.
    private val statusListeners = CopyOnWriteArraySet<(HarnessBacklogStatus) -> Unit>()

    internal fun addStatusListener(listener: (HarnessBacklogStatus) -> Unit) {
        statusListeners += listener
    }

    internal fun removeStatusListener(listener: (HarnessBacklogStatus) -> Unit) {
        statusListeners -= listener
    }

    override fun isIsolatedSecondaryProcess(): Boolean = TileProcessSupport.isTileProcess(this)

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (isIsolatedSecondaryProcess()) {
            super.onConfigurationChanged(newConfig)
            return
        }
        super.onConfigurationChanged(newConfig)
        ObserverNotification.ensureChannel(this)
        JournalPushPoster(this).renameChannelIfPresent()
        ImportUploadNotification.renameChannelIfPresent(this)
        ExportDownloadNotification.renameChannelIfPresent(this)
        ObserverNotification.stopAction?.let { action ->
            ObserverNotification.stopAction = Notification.Action.Builder(0, ObserverNotification.TEXT_STOP, action.actionIntent).build()
        }
        // The widget fits its lines to the text scale and bold-text setting, so a change to either
        // re-fits it; the host would otherwise redraw the old line set at the new size.
        if (::widgetCoordinator.isInitialized) refreshWidgetAndUpdate()
        if (runtime.containerIfInitialized != null) sourcesCatalog.refresh(force = false)
        PhoneShortcuts.refresh(this)
        notifyTileStateChanged()
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Application.getProcessName() is filled in at process start on API 28+,
        // so this read is valid here, after super.attachBaseContext. The tile
        // process does not install the age gate. Below API 28 the helper returns
        // false and the gate still installs; tiles are not admitted that low.
        if (!TileProcessSupport.isTileProcess(this)) {
            AgeSignalGate.install(this)
        }
        app.solstone.observer.formfactor.shared.AndroidPhoneText(this).install()
        // Field initializers run before attachment; resolve their display placeholders again.
        cachedWidgetModel = emptyWidgetModel()
        cachedIntakeModel = derivePhoneIntakeNotification(snapshot = null, fgsLive = false, desiredOn = false)
    }

    override fun onCreate() {
        if (isIsolatedSecondaryProcess()) {
            super.onCreate()
            if (BuildConfig.GLOW && TileProcessSupport.isTileProcess(this)) {
                // Chromium may defer deletion of a profile that is still bound
                // to a renderer. No tile has persistent profile state. Wipe
                // only this process's disposable store before WebView starts.
                val marker = noBackupFilesDir.resolve("glow-renderer")
                if (marker.isFile) {
                    val tiles = getDir("webview_" + SolstoneTileHost.TILE_DATA_SUFFIX, MODE_PRIVATE)
                    check(tiles.deleteRecursively())
                    check(marker.delete())
                }
            }
            SolstoneTileHost.initTileProcess(this)
            return
        }
        if (BuildConfig.GLOW) glow.recover()
        PhoneDiagLog.install(applicationContext.filesDir)
        ObserverForegroundService.lifecycleDiag = { PhoneDiagLog.appendRaw(it) }
        SyncWorker.syncDiag = { PhoneDiagLog.appendRaw(it) }
        DialDiagnostics.sink = { PhoneDiagLog.appendRaw(it) }
        app.solstone.platform.work.ImportUploadWake.onNetworkRecovery = {
            if (BuildConfig.GLOW && !AgeSignalGate.closed()) glow.reconnected()
            ImportUploadJobService.wakeOnNetworkRecovery()
            ImportUploadScheduler.resumePendingLargeImports(applicationContext)
        }
        installPushRegistration(
            port = UnifiedPushDistributorPort(this),
            enabled = BuildConfig.PUSH_REGISTRATION,
            log = { line -> PhoneDiagLog.appendRaw(line) },
            enqueue = { SyncScheduler.enqueueNow(this, phoneSpec.stream) },
            pushPresentation = true,
        )
        super.onCreate()
        app.solstone.observer.phone.garmin.GarminCourierRuntime.ensureStartedIfActivated(this)
        PhoneShortcuts.refresh(this)
        ObserverNotification.ensureChannel(this)
        JournalPushPoster(this).renameChannelIfPresent()
        startNoticeLive(this)
        if (keyedSyncEnabled) {
            val keyed = syncStores(this).keyedJournal()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                keyed.observed.combine(keyed.cleared) { o, c -> o to c }.collect {
                    if (!AgeSignalGate.closed() && it.first === KeyedJournal.Empty) keyed.confirmedPairing()
                    notifyKeyedConnectivityChanged()
                }
            }
        }
        ImportUploadNotification.renameChannelIfPresent(this)
        ExportDownloadNotification.renameChannelIfPresent(this)
        ObserverForegroundService.captureWishTypes = {
            val store = FileSourceWishStore(filesDir.resolve("source-wishes"))
            val base = when (val read = store.read()) {
                is WishStoreState.Unreadable -> null
                WishStoreState.Absent -> emptySet()
                is WishStoreState.Loaded -> {
                    val wishes = read.wishes
                    val set = linkedSetOf<CaptureForegroundType>()
                    if (wishes["audio"] == SourceWish.On) set.add(CaptureForegroundType.MICROPHONE)
                    if (wishes["location"] == SourceWish.On) set.add(CaptureForegroundType.LOCATION)
                    if (wishes["camera"] == SourceWish.On) set.add(CaptureForegroundType.CAMERA)
                    set
                }
            }
            if (ObserverForegroundService.isSessionPromotable()) {
                if (base != null) base + CaptureForegroundType.MEDIA_PROJECTION else null
            } else {
                base
            }
        }
        audioOffNotices = PhoneAudioOffNoticeStore(applicationContext)
        widgetStartOutcomes = PhoneWidgetStartOutcomeStore(applicationContext)
        widgetCoordinator = PhoneWidgetCoordinator(applicationContext)
        runtime.onContainerInitialized(::onContainerInitialized)
        ObserverNotification.decorator = ObserverNotificationDecorator(::decorateObserverNotification)
        ObserverNotification.startAction = startCaptureAction(applicationContext, isRunning = false, hasEnabledSources = false)
        val stopPendingIntent = PendingIntent.getBroadcast(
            applicationContext,
            STOP_CAPTURE_REQUEST_CODE,
            Intent(applicationContext, PhoneObserverStopReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        ObserverNotification.stopAction = Notification.Action.Builder(0, ObserverNotification.TEXT_STOP, stopPendingIntent).build()
        ObserverForegroundService.onForegroundChanged = { live ->
            // Running, so no longer refused. Kept, it would come back after a restart as a fault on whatever is on by then.
            if (live) widgetStartOutcomes.clear()
            if (!live && suppressInactiveReplacement) {
                suppressInactiveReplacement = false
                inactiveNotificationRequested = false
            } else {
                inactiveNotificationRequested = !live
            }
            refreshWidgetAndUpdate()
        }
        ObserverForegroundService.intakeStartHandler = object : ObserverIntakeStartHandler {
            /** The notification's start is the owner asking, as any switch is, so it clears the stop. */
            private fun ownerAskedToStart() {
                PhoneDiagLog.appendRaw("kind=intake action=start from=notification")
                OwnerStoppedStore(this@PhoneApplication).clear()
                audioOffNotices.clear()
            }

            override fun onIntakeStartedWithoutObserver() {
                ownerAskedToStart()
                // Before the next line, which reads the last refusal back.
                widgetStartOutcomes.clear()
                // The notification outlives the process, and the sources that go on by themselves start with this.
                runtime.container()
                refreshWidgetAndUpdate()
            }

            override fun onIntakeStarted() {
                ownerAskedToStart()
                val readiness = runtime.container().controller.startWhenAlreadyForeground()
                if (!readiness.allowed) return onIntakeStartRefused(readiness.blockers.first())
                widgetStartOutcomes.clear()
                refreshWidgetAndUpdate()
            }

            override fun onIntakeStartRefused(reason: ReasonCode) {
                PhoneDiagLog.appendRaw("kind=intake action=start_refused reason=${reason.name} from=notification")
                runtime.container().controller.recordStartRefusal()
                widgetStartOutcomes.recordRefusal(reason)
                refreshWidgetAndUpdate()
            }
        }
        ObserverForegroundService.widgetStartHandler = object : ObserverWidgetStartHandler {
            override fun onForegroundServiceStarted(sourceId: String) {
                // ⚠ Turning a source on from the home-screen widget is the owner asking, exactly
                // like the in-app toggle — so it clears the stop, or resume would refuse to bring
                // the service back and the widget would look broken. ⛔ And it is the same event
                // for the event log: a toggle that only the shell records leaves the widget's own
                // switches invisible to an owner reading back what happened.
                val triggerSource = takeExternalAudioStartSource()
                PhoneDiagLog.appendRaw("kind=source id=$sourceId wish=on from=$triggerSource")
                OwnerStoppedStore(this@PhoneApplication).clear()
                when (val activation = runtime.container().activateSourceWhenAlreadyForeground(sourceId)) {
                    is ForegroundSourceActivation.Actuated -> if (activation.result == SourceToggleResult.Applied) {
                        widgetStartOutcomes.clear()
                        if (sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID) {
                            audioOffNotices.clear()
                        }
                    }
                    is ForegroundSourceActivation.StartRefused -> {
                        runtime.containerIfInitialized?.controller?.recordStartRefusal()
                        widgetStartOutcomes.recordRefusal(activation.reason)
                    }
                }
                refreshWidgetAndUpdate()
            }

            override fun onForegroundServiceStartRefused(sourceId: String, reason: ReasonCode) {
                // A PendingIntent denial before service entry cannot reach this handler to retain its reason.
                takeExternalAudioStartSource()
                runtime.containerIfInitialized?.controller?.recordStartRefusal()
                widgetStartOutcomes.recordRefusal(reason)
                refreshWidgetAndUpdate()
            }
        }
    }

    private val gapAlarmScheduler by lazy {
        DeduplicatingGapWindowScheduler(PhoneGapWindowScheduler(this))
    }

    private fun widgetPairing(status: PhoneStatusModel): PhoneStatusModel {
        if (!keyedSyncEnabled || AgeSignalGate.closed() || status.paired) return status
        val journal = syncStores(this).keyedJournal()
        val live = journal.observed.value
        val online = (live as? KeyedJournal.Admission)?.isAlive() == true
        val saved = live === KeyedJournal.Empty && journal.peekConfirmedPairing() != null
        return status.withAdmission(active = online, pairedOffline = saved)
    }

    internal fun widgetModel(): PhoneObserverWidgetModel {
        if (runtime.containerIfInitialized != null) return cachedWidgetModel
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val status = coldPhoneStatus(filesDir, cacheDir, now, zone).copy(
            awaitingMarkConfirmation = runCatching { phoneAwaitingMarkConfirmation(this) }.getOrDefault(false),
            refused = runCatching { storedRefusal() }.getOrDefault(false),
        )
        syncGapAlarm(gapAlarmScheduler, status, now, zone)
        return renderPhoneObserverWidget(
            readModel = SourcesReadModel(
                observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
                sources = emptyList(),
            ),
            statusModel = widgetPairing(status),
            startOutcome = PhoneWidgetStartOutcome.None,
            notice = audioOffNotices.read(),
            keptCurrent = ObserverForegroundService.heldCaptureForegroundTypes != null,
            micHeld = audioMicHeld(),
        )
    }

    private fun audioMicHeld(): Boolean =
        ObserverForegroundService.heldCaptureForegroundTypes?.contains(CaptureForegroundType.MICROPHONE) == true

    private fun storedRefusal(): Boolean {
        val stores = syncStores(applicationContext)
        val pairing = stores.identityMutator.currentPairingGeneration() ?: return false
        return stores.pairingRefusalStore?.refusedFor(pairing) == true
    }

    internal fun refreshWidgetAfterGapSeen() {
        gapAlarmScheduler.reset()
        refreshWidgetAndUpdate()
    }

    internal fun intakeModel(): PhoneIntakeNotificationModel = cachedIntakeModel

    internal fun turnAudioOffFromWidget() {
        turnAudioOffFromExternal(TRIGGER_SOURCE_WIDGET)
    }

    internal fun turnAudioOffFromExternal(source: String) {
        val safeSource = when (source) {
            TRIGGER_SOURCE_SHORTCUT, TRIGGER_SOURCE_TILE, TRIGGER_SOURCE_WIDGET -> source
            else -> TRIGGER_SOURCE_WIDGET
        }
        PhoneDiagLog.appendRaw("kind=source id=$PHONE_WIDGET_AUDIO_SOURCE_ID wish=off from=$safeSource")
        performAudioOffInternal()
        refreshWidgetAndUpdate()
    }

    internal fun recordExternalAudioStartRefusal(
        reason: ReasonCode,
        error: String? = null,
        source: String? = null,
    ) {
        val pendingSource = takeExternalAudioStartSource()
        val resolvedSource = when (source ?: pendingSource) {
            TRIGGER_SOURCE_SHORTCUT, TRIGGER_SOURCE_TILE, TRIGGER_SOURCE_WIDGET -> source ?: pendingSource
            else -> TRIGGER_SOURCE_WIDGET
        }
        PhoneDiagLog.appendRaw(
            "kind=source id=$PHONE_WIDGET_AUDIO_SOURCE_ID action=start_refused reason=${reason.name} error=${error ?: "unknown"} from=$resolvedSource",
        )
        ObserverForegroundService.widgetStartHandler?.onForegroundServiceStartRefused(PHONE_WIDGET_AUDIO_SOURCE_ID, reason)
        ObserverForegroundService.postAttentionNotification(applicationContext)
        notifyTileStateChanged()
    }

    internal fun turnAudioOffFromApp() {
        performAudioOffInternal()
        refreshWidgetAndUpdate()
    }

    private fun performAudioOffInternal() {
        val container = runtime.containerIfInitialized
        val permissions = container?.controller?.permissionStatus ?: AndroidPermissionStatusReader(this).read()
        val declared = ObserverForegroundService.declaredCaptureForegroundTypes ?: emptySet()
        val serviceHeld = ObserverForegroundService.heldCaptureForegroundTypes != null
        val registrationIds = captureSourceIdentities().map { it.sourceId }
        val wishStore = FileSourceWishStore(filesDir.resolve("source-wishes"))
        val ownerStoppedStore = OwnerStoppedStore(this)
        val desiredStore = SharedPreferencesDesiredObservingStore(this)

        val commitThroughRegistry: (() -> AudioOffCommit)? = if (container != null) {
            {
                val preWishes = container.sources.snapshot().sources.associate { it.sourceId to it.wish }
                when (val result = container.sources.setWish(PHONE_WIDGET_AUDIO_SOURCE_ID, SourceWish.Off)) {
                    is SourceToggleResult.NotSaved -> AudioOffCommit(result.outcome, preWishes)
                    else -> {
                        val postWishes = container.sources.snapshot().sources.associate { it.sourceId to it.wish }
                        AudioOffCommit(WishSaveOutcome.Committed, postWishes)
                    }
                }
            }
        } else {
            null
        }

        performAudioOff(
            registrationIds = registrationIds,
            readStore = { wishStore.read() },
            saveResolved = { wishStore.saveAll(it) },
            commitThroughRegistry = commitThroughRegistry,
            microphoneGranted = permissions.microphoneGranted,
            cameraGranted = permissions.cameraGranted,
            locationGranted = permissions.locationGranted,
            declared = declared,
            serviceHeld = serviceHeld,
            mediaProjectionPromotable = ObserverForegroundService.isSessionPromotable(),
            narrowRunningMask = { ObserverForegroundService.narrowRunningMask(it) },
            stop = { endSession ->
                if (serviceHeld) {
                    suppressInactiveReplacement = true
                    inactiveNotificationRequested = false
                    ObserverForegroundService.stop(this)
                } else if (endSession) {
                    ObserverForegroundService.stop(this)
                }
                if (container != null) {
                    if (endSession) {
                        container.controller.stop()
                    } else {
                        container.sources.stopEnginesOutside(emptySet())
                    }
                }
            },
            recordOwnerStopped = { ownerStoppedStore.recordStopped() },
            commitDesiredOff = { desiredStore.commitDesiredOff() },
            publishNotice = { audioOffNotices.recordNotice(it) },
            clearNotice = { audioOffNotices.clear() },
        )
    }

    internal fun applyEffectiveCapture(ownerTurnedSourceOff: Boolean) {
        // Consent handoff and service entry run on main. Serialize resume reconciliation
        // with them so an off snapshot cannot stop a newly requested foreground service.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                applyEffectiveCapture(ownerTurnedSourceOff)
            }
            return
        }
        if (ObserverForegroundService.screenConsentToken != null) return
        val container = runtime.containerIfInitialized ?: return
        val permissions = container.controller.permissionStatus
        val declared = ObserverForegroundService.declaredCaptureForegroundTypes ?: emptySet()
        val wishedTypes = container.sources.snapshot().sources
            .filter { it.wish == SourceWish.On }
            .mapNotNull { captureForegroundTypeForSourceId(it.sourceId) }
            .toSet()
        val plan = effectiveCapturePlan(
            microphoneGranted = permissions.microphoneGranted,
            cameraGranted = permissions.cameraGranted,
            locationGranted = permissions.locationGranted,
            declared = declared,
            wishedOn = wishedTypes,
            liveHeld = ObserverForegroundService.heldCaptureForegroundTypes,
            mediaProjectionPromotable = ObserverForegroundService.isSessionPromotable(),
        )

        if (plan.endSession) {
            if (ownerTurnedSourceOff && container.sources.snapshot().sources.none {
                    it.sourceId in SOURCES_WITHOUT_OBSERVER && it.wish == SourceWish.On
                }) {
                OwnerStoppedStore(this).recordStopped()
            }
            SharedPreferencesDesiredObservingStore(this).commitDesiredOff()
            if (ObserverForegroundService.heldCaptureForegroundTypes != null) {
                suppressInactiveReplacement = true
            }
            inactiveNotificationRequested = false
            container.controller.stop()
        } else {
            val liveHeld = ObserverForegroundService.heldCaptureForegroundTypes
            if (liveHeld != null && liveHeld != plan.types) {
                ObserverForegroundService.refreshRunningCaptureTypes(this)
            }
            container.sources.stopEnginesOutside(plan.types)
        }
        CalendarRuntimes.current?.onResume()
    }

    /** The owner turned [sourceId] on, it is saved, and its permission is there. */
    internal fun beginSource(sourceId: String, container: ObserverAppContainer) {
        if (sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID) audioOffNotices.clear()
        OwnerStoppedStore(this).clear()
        container.controller.ensureObserving()
    }

    private fun handlePhoneResume(container: ObserverAppContainer) {
        val permissions = container.controller.refreshPermissions()
        val requestStore = CapturePermissionRequestStore(this)
        val awaiting = requestStore.readAwaiting()
        var grantCalledEnsureObserving = false
        if (awaiting != null) {
            // The request is over, whether or not its answer was delivered.
            container.sources.setPermissionRequestInFlight(null)
            if (awaiting.sourceId == CALENDAR_STREAM) {
                // Resume must not write calendar On or Off. The setup pane owns that wish.
                requestStore.clearAwaiting()
            } else {
                val required = container.sources.requiredPermissions(awaiting.sourceId)
                val granted = required.isNotEmpty() && required.all {
                    checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
                }
                if (granted) {
                    val result = container.sources.setWish(awaiting.sourceId, SourceWish.On)
                    if (sourceOnStep(result, granted = true) == SourceOnStep.BEGIN) {
                        beginSource(awaiting.sourceId, container)
                        if (ObserverForegroundService.heldCaptureForegroundTypes != null) {
                            ObserverForegroundService.refreshRunningCaptureTypes(this)
                        }
                        grantCalledEnsureObserving = true
                    }
                    requestStore.clearAwaiting()
                } else {
                    when (denialWishWrite(awaiting.priorWish)) {
                        DenialWishWrite.RemoveEntry -> container.sources.clearExpressedWish(awaiting.sourceId)
                        DenialWishWrite.KeepOff -> container.sources.setWish(awaiting.sourceId, SourceWish.Off)
                        DenialWishWrite.KeepOn -> Unit
                    }
                    requestStore.clearAwaiting()
                }
            }
        }
        if (!grantCalledEnsureObserving) {
            applyEffectiveCapture(ownerTurnedSourceOff = false)
        }
    }

    internal fun stopObserverFromNotification() {
        // ⚠ Recorded BEFORE the stop, so a process death between the two cannot lose the owner's
        // decision and leave resume free to restart intake.
        val stopSaved = OwnerStoppedStore(this).recordStopped()
        CalendarRuntimes.current?.onOwnerStopped()
        app.solstone.platform.obsidian.ObsidianRuntimes.current?.onOwnerStopRequested(stopSaved)
        app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.onOwnerStopRequested()
        app.solstone.platform.folders.FoldersRuntimes.current?.onOwnerStopRequested()
        ObserverForegroundService.clearScreenConsent()
        runtime.containerIfInitialized?.controller?.stop()
    }

    /**
     * A new journal gets each source's first setup again. Obsidian sends its
     * tree once more; calendar and screenshots go back to `ready to set up` and ask how far back.
     * Blocks until each source has saved its restart, and runs before the pairing is confirmed.
     */
    internal fun restartSourcesForNewJournal(stopOnFailure: Boolean = false): Boolean {
        val sources = runtime.container().sources
        fun restart(name: String, saved: Boolean?): Boolean {
            if (saved == false) PhoneDiagLog.appendRaw("kind=source reason=restart_not_saved source=$name")
            return saved == true
        }
        val steps = listOf<() -> Boolean>(
            { restart("calendar", calendarSessionForWork()?.restartFirstSetup()) },
            { restart("obsidian", obsidianSessionForWork()?.restartFirstSetup()) },
            { restart("screenshots", screenshotsSessionForWork()?.restartFirstSetup()) },
            { restart("folders", foldersSessionForWork()?.restartFirstSetup()) },
            { sources.clearExpressedWish(CALENDAR_STREAM) },
            { sources.clearExpressedWish(app.solstone.core.sources.SCREENSHOTS_STREAM) },
            { sources.clearExpressedWish(app.solstone.core.sources.FOLDERS_SOURCE_ID) },
        )
        var allOk = true
        for (step in steps) {
            if (!step()) {
                allOk = false
                if (stopOnFailure) return false
            }
        }
        return allOk
    }

    private var obsidianStopObservation: AutoCloseable? = null
    private fun startObsidianSession(container: ObserverAppContainer) {
        if (app.solstone.platform.obsidian.ObsidianRuntimes.current != null) return
        container.obsidianNeedsAttention = {
            val ui = app.solstone.platform.obsidian.ObsidianRuntimes.current?.ui
            ui != null && (
                ui.isChoiceUnsaved ||
                    app.solstone.platform.obsidian.isObsidianAttentionFault(ui.fault, enabled = ui.enabled) ||
                    (ui.enabled && ui.persistedReadFailure)
                )
        }
        container.obsidianHasAccess = { app.solstone.platform.obsidian.ObsidianRuntimes.current?.hasAccess() == true }
        container.obsidianPaused = { app.solstone.platform.obsidian.ObsidianRuntimes.current?.isPaused() == true }
        container.obsidianCapability = { app.solstone.platform.obsidian.ObsidianRuntimes.current?.ui?.capability }
        app.solstone.platform.obsidian.ObsidianSession(
            mayReleaseTree = this::mayReleaseTree,
            currentJournalId = { syncStores(this).segmentDestination(this, loadOffline = true).instanceId },
            context = this, database = container.persistenceDatabase(), spoolDir = container.spoolDirectory(),
            wishOn = { container.sources.snapshot().sources.any { it.sourceId == app.solstone.core.sources.OBSIDIAN_STREAM && it.wish == SourceWish.On } },
            setEnabled = { on ->
                val result = container.sources.setWish(app.solstone.core.sources.OBSIDIAN_STREAM, if (on) SourceWish.On else SourceWish.Off)
                val accepted = result is SourceToggleResult.Applied || result is SourceToggleResult.AwaitingObserver
                accepted
            },
            ownerStopWitness = { OwnerStoppedStore(this).stopWitness() },
            onSealed = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = { container.sources.refreshSubscribers() },
        ).onProcessStart()
        obsidianStopObservation?.close()
        obsidianStopObservation = OwnerStoppedStore(this).observeStop {
            app.solstone.platform.obsidian.ObsidianRuntimes.current?.onPauseChanged()
        }
    }

    private var screenshotsStopObservation: AutoCloseable? = null
    private fun startScreenshotsSession(container: ObserverAppContainer) {
        if (app.solstone.platform.screenshots.ScreenshotsRuntimes.current != null) return
        container.screenshotsHasAccess = { app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.hasAccess() == true }
        container.screenshotsPaused = { app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.isPaused() == true }
        container.screenshotsCapability = { app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.ui?.capability }
        app.solstone.platform.screenshots.ScreenshotSession(
            currentJournalId = { syncStores(this).segmentDestination(this, loadOffline = true).instanceId },
            context = this,
            database = container.persistenceDatabase(),
            spoolDir = container.spoolDirectory(),
            wishOn = {
                container.sources.snapshot().sources.any {
                    it.sourceId == app.solstone.core.sources.SCREENSHOTS_STREAM && it.wish == SourceWish.On
                }
            },
            setEnabled = { on ->
                val result = container.sources.setWish(
                    app.solstone.core.sources.SCREENSHOTS_STREAM,
                    if (on) SourceWish.On else SourceWish.Off,
                )
                result is SourceToggleResult.Applied || result is SourceToggleResult.AwaitingObserver
            },
            ownerStopped = { OwnerStoppedStore(this).ownerStopped() },
            onSealed = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = { container.sources.refreshSubscribers() },
            isTurnedOff = { container.sources.isReadAndNotOn(app.solstone.core.sources.SCREENSHOTS_STREAM) },
        ).onProcessStart()
        screenshotsStopObservation?.close()
        screenshotsStopObservation = OwnerStoppedStore(this).observeStop {
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.onPauseChanged()
        }
    }

    private var foldersStopObservation: AutoCloseable? = null
    private fun startFoldersSession(container: ObserverAppContainer) {
        if (app.solstone.platform.folders.FoldersRuntimes.current != null) return
        container.foldersNeedsAttention = {
            app.solstone.platform.folders.FoldersRuntimes.current?.registryStatus()?.anyNeedsAttention == true
        }
        container.foldersHasAccess = {
            app.solstone.platform.folders.FoldersRuntimes.current?.registryStatus()?.allAccessOk != false
        }
        container.foldersPaused = {
            app.solstone.platform.folders.FoldersRuntimes.current?.registryStatus()?.allPaused == true
        }
        container.foldersPending = {
            app.solstone.platform.folders.FoldersRuntimes.current?.sealedPendingCount() ?: 0
        }
        val stores = syncStores(this)
        app.solstone.platform.folders.FoldersSession(
            mayReleaseTree = this::mayReleaseTree,
            context = this,
            wishOn = {
                container.sources.snapshot().sources.any {
                    it.sourceId == app.solstone.core.sources.FOLDERS_SOURCE_ID && it.wish == SourceWish.On
                }
            },
            setEnabled = { on ->
                val result = container.sources.setWish(
                    app.solstone.core.sources.FOLDERS_SOURCE_ID,
                    if (on) SourceWish.On else SourceWish.Off,
                )
                result is SourceToggleResult.Applied || result is SourceToggleResult.AwaitingObserver
            },
            clearWish = { container.sources.clearExpressedWish(app.solstone.core.sources.FOLDERS_SOURCE_ID) },
            ownerStopped = { OwnerStoppedStore(this).ownerStopped() },
            onQueued = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = {
                container.sources.refreshSubscribers()
                refreshWidgetAndUpdate()
            },
            openLiveClient = {
                val active = stores.authorizedPairing { !AgeSignalGate.closed() } ?: return@FoldersSession null
                runCatching {
                    stores.openAuthorizedClient(active.pairing, allowed = { !AgeSignalGate.closed() })
                }.getOrNull()
            },
            obsidianIdentity = {
                val obs = app.solstone.platform.obsidian.ObsidianRuntimes.current?.ui
                val uri = obs?.treeUri?.takeIf { obs.configured }
                if (uri != null) {
                    val parsed = android.net.Uri.parse(uri)
                    app.solstone.core.folders.FolderIdentity(
                        id = "obsidian",
                        treeUri = uri,
                        canonicalPath = app.solstone.platform.folders.AndroidFolderFileSystem.canonicalPathFor(parsed),
                        name = obs.vault ?: "Obsidian",
                    )
                } else null
            },
            screenshotsIdentity = {
                val sess = app.solstone.platform.screenshots.ScreenshotsRuntimes.current
                val uri = sess?.grantedTreeUri()?.takeIf { sess.ui.accessGranted }
                if (uri != null) {
                    val parsed = android.net.Uri.parse(uri)
                    app.solstone.core.folders.FolderIdentity(
                        id = "screenshots",
                        treeUri = uri,
                        canonicalPath = app.solstone.platform.folders.AndroidFolderFileSystem.canonicalPathFor(parsed),
                        name = sess.ui.folderName,
                    )
                } else null
            },
        ).onProcessStart()
        foldersStopObservation?.close()
        foldersStopObservation = OwnerStoppedStore(this).observeStop {
            app.solstone.platform.folders.FoldersRuntimes.current?.onPauseChanged()
        }
    }

    private var calendarStopObservation: AutoCloseable? = null
    private fun startCalendarSession(container: ObserverAppContainer) {
        if (CalendarRuntimes.current != null) return
        container.calendarNeedsAttention = {
            CalendarRuntimes.current?.ui?.readFailed == true
        }
        CalendarSession(
            context = this,
            database = container.persistenceDatabase(),
            spoolDir = container.spoolDirectory(),
            permission = {
                checkSelfPermission(android.Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            },
            wishOn = {
                !OwnerStoppedStore(this).ownerStopped() && container.sources.snapshot().sources.any { it.sourceId == CALENDAR_STREAM && it.wish == SourceWish.On }
            },
            setEnabled = { on ->
                val result = container.sources.setWish(CALENDAR_STREAM, if (on) SourceWish.On else SourceWish.Off)
                val accepted = result is SourceToggleResult.Applied || result is SourceToggleResult.AwaitingObserver
                if (accepted && on) OwnerStoppedStore(this).clear()
                accepted
            },
            onSealed = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = { container.sources.refreshSubscribers() },
            gaps = gapStore(filesDir),
        )
        CalendarRuntimes.current?.onProcessStart()
        calendarStopObservation?.close()
        // The stop itself reaches calendar from the action that records it.
        calendarStopObservation = OwnerStoppedStore(this).observeStop {
            if (!OwnerStoppedStore(this).ownerStopped()) CalendarRuntimes.current?.onResume()
        }
    }

    private val pairingFollowExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-pairing-follow").apply { isDaemon = true }
    }

    /**
     * What this process knows about unknown-journal sightings is about one pairing, and does not
     * outlive it, whichever surface changed it. When the pairing commits to a different journal
     * instance, review-staged imports from the prior journal reset back to pending so they deliver
     * cleanly to the new journal without ever querying Journal B with Journal A's `import_id`.
     */
    private fun followPairing() {
        val publisher = syncStores(applicationContext).publisher
        val resetForSnapshot = { snapshot: app.solstone.core.identity.PairingGraphSnapshot ->
            val committed = snapshot as? app.solstone.core.identity.PairingGraphSnapshot.Committed
            if (committed != null) {
                pairingFollowExecutor.execute {
                    runCatching {
                        val importStore = ImportIntake.get(applicationContext).store
                        importStore.resetReviewItemsForInstanceChange(committed.home.instanceId)
                        importStore.resetUploadSessionsForInstanceChange(committed.home.instanceId)
                    }
                }
            }
        }
        val initial = publisher.currentSnapshot()
        DialDiagnostics.sightings.followPairing(initial)
        resetForSnapshot(initial)
        publisher.subscribe { next ->
            DialDiagnostics.sightings.followPairing(next)
            resetForSnapshot(next)
        }
    }

    private fun onContainerInitialized(container: ObserverRuntimeContainer) {
        inactiveNotificationRequested = false
        gapAlarmScheduler.reset()
        widgetCoordinator.resetDedupe()
        sharedSources // Restore or retire the pairing-bound view before showing the shell.
        sourcesCatalog // Subscribe to pairing/confirmation changes before showing the shell.
        tilePins // Restore or clear the pairing's stored pin list before showing the shell.
        followPairing()
        if (BuildConfig.GLOW) glow.follow()
        // ⚠ Installed here rather than passed in, because the container is shared with surfaces that
        // have no stop control. Without it a stopped source reads `setting up / getting ready…`
        // while nothing is getting ready.
        (container as? ObserverAppContainer)?.let { app ->
            val stopped = OwnerStoppedStore(this)
            app.ownerStoppedProvider = { stopped.ownerStopped() }
            app.onScreenOwnerStart = { stopped.clear() }
            app.phoneResumeHandler = { handlePhoneResume(app) }
            app.sources.onStoreReadAgain = { applyEffectiveCapture(ownerTurnedSourceOff = false) }
            startCalendarSession(app)
            startObsidianSession(app)
            startScreenshotsSession(app)
            startFoldersSession(app)
        }
        container.controller.onEffectiveCaptureEmpty = {
            applyEffectiveCapture(ownerTurnedSourceOff = false)
        }
        if (widgetStartOutcomes.read() is PhoneWidgetStartOutcome.Refused) {
            container.controller.recordStartRefusal()
        }
        container.setBackgroundStatusRefreshListener {
            widgetCoordinator.refreshAndUpdateIfChanged {
                refreshWidgetModel(container)
                cachedWidgetModel
            }
        }
        container.sources.subscribe {
            refreshWidgetAndUpdate()
        }
        refreshWidgetAndUpdate()
    }

    internal fun notifyKeyedConnectivityChanged() {
        if (::widgetCoordinator.isInitialized) refreshWidgetAndUpdate()
    }

    private fun refreshWidgetAndUpdate() {
        widgetCoordinator.refreshAndUpdateAll {
            refreshWidgetModel()
            cachedWidgetModel
        }
    }

    @Synchronized
    internal fun refreshWidgetModel(
        container: ObserverRuntimeContainer? = runtime.containerIfInitialized,
        readSources: () -> SourcesReadModel? = {
            val override = sourceReadOverride
            if (override != null) override(container) else container?.sources?.snapshot()
        },
    ) {
        val desiredOn = container?.controller?.desiredOn ?: false
        val fgsLive = ObserverForegroundService.heldCaptureForegroundTypes != null
        var readModel: SourcesReadModel? = null
        cachedIntakeModel = derivePhoneIntakeNotificationCatching(
            supplier = {
                readSources().also { readModel = it }
            },
            fgsLive = fgsLive,
            desiredOn = desiredOn,
        )
        val hasEnabledSources = readModel?.sources?.any { it.wish == SourceWish.On } == true
        if (readModel?.sources?.any { it.sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID && it.state == SourceState.ON } == true) {
            widgetStartOutcomes.clear()
        }
        ObserverNotification.startAction = startCaptureAction(applicationContext, fgsLive, hasEnabledSources)
        // Publish the prepared result even when the source read failed. Neither a
        // second source read nor the journal status read may suppress this update.
        if (fgsLive) {
            ObserverForegroundService.refreshOngoingNotification(applicationContext, cachedIntakeModel.stateWord == phoneText("android.push.needs.attention"))
        } else if (inactiveNotificationRequested) {
            ObserverForegroundService.refreshAttentionNotification(applicationContext, stopped = !desiredOn)
        } else {
            ObserverForegroundService.refreshInactiveNotification(applicationContext, stopped = !desiredOn)
        }

        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val statusRead = container?.let { initialized ->
            runCatching {
                val backlog = PhoneStatusSupplier.forContainer(initialized).invoke()
                statusListeners.forEach { listener -> runCatching { listener(backlog) } }
                phoneStatusSnapshotOf(
                    backlog = backlog,
                    registered = readModel?.sources.orEmpty(),
                    awaitingMarkConfirmation = phoneAwaitingMarkConfirmation(applicationContext),
                    recoveryCompleted = initialized.recoveryCompleted,
                    audioAwaitingCustody = phoneAudioAwaitingCustody(applicationContext, initialized),
                    gaps = phoneGapStatus(applicationContext, initialized.noticesMayShow, now, zone),
                ).status
            }
        }
        // A status read that failed knows nothing about the link, which is not the same as not paired.
        val statusModel = widgetPairing(statusRead?.getOrNull() ?: coldPhoneStatus(filesDir, cacheDir, now, zone))
        statusRead?.getOrNull()?.let { model ->
            val advertised = readModel?.let {
                runCatching {
                    // A heartbeat establishes contact only. A committed bundle establishes a configured courier.
                    val received = (container as? ObserverAppContainer)?.persistenceDatabase()?.watchSourceDao()?.firstReceiptEpochMs()
                    val contact = if (received != null) app.solstone.observer.phone.wear.PhoneWatchContactStore(this).read() else null
                    val expectedVersion = if (contact?.isGarmin == true) {
                        app.solstone.core.watch.courier.GarminSlv3Protocol.PROTO_VERSION
                    } else {
                        app.solstone.core.watch.courier.WatchCourierProtocol.PROTOCOL_VERSION
                    }
                    val watchState = when {
                        received == null -> null
                        contact?.version != null && contact.version != expectedVersion -> "needs_attention"
                        else -> "on"
                    }
                    declaration(it, watchState)
                }.getOrNull()
            }
            val online = model.online || (keyedSyncEnabled && !AgeSignalGate.closed() &&
                (syncStores(this).keyedJournal().observed.value as? KeyedJournal.Admission)?.isAlive() == true)
            sharedSources.update(online, advertised)
            tilePins.onConnectivityChanged(online)
        }
        // The alarm follows the line the widget shows, which leaves the link out with no service running.
        syncGapAlarm(
            gapAlarmScheduler,
            if (fgsLive) statusModel else statusModel.copy(connectivityKnown = false),
            now,
            zone,
        )
        val notice = audioOffNotices.read()
        val presentedReadModel = presentAudioOffNotice(readModel, notice)
        cachedWidgetModel = renderPhoneObserverWidget(
            readModel = presentedReadModel,
            statusModel = statusModel,
            startOutcome = widgetStartOutcomes.read(),
            notice = notice,
            keptCurrent = fgsLive,
            micHeld = audioMicHeld(),
        )
        notifyTileStateChanged()
    }

    private fun startCaptureAction(
        context: Context,
        isRunning: Boolean,
        hasEnabledSources: Boolean,
    ): Notification.Action? {
        if (!shouldOfferStartAction(isRunning = isRunning, hasEnabledSources = hasEnabledSources)) return null
        val pendingIntent = PendingIntent.getForegroundService(
            context,
            START_CAPTURE_REQUEST_CODE,
            ObserverForegroundService.intakeStartIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        return Notification.Action.Builder(0, ObserverNotification.TEXT_START_INTAKE, pendingIntent).build()
    }

    private fun decorateObserverNotification(context: Context, builder: Notification.Builder) {
        // Notification decoration performs no Room or filesystem I/O; it renders only the snapshot
        // refreshed from background work.
        val model = cachedIntakeModel
        builder.setContentText(model.stateWord)
        val routeIntent = pendingIntentForRoute(context, model.route)
        if (routeIntent != null) {
            builder.setContentIntent(routeIntent)
        }
    }

    private fun pendingIntentForRoute(context: Context, route: PhoneRoute?): PendingIntent? {
        val launchIntent = if (route != null) {
            Intent(context, PhoneShellActivity::class.java).apply {
                putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(route))
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        } else {
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            } ?: return null
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(
            context,
            PHONE_ROUTE_REQUEST_CODE,
            launchIntent,
            flags,
        )
    }

    private companion object {
        const val START_CAPTURE_REQUEST_CODE = 201
        const val STOP_CAPTURE_REQUEST_CODE = 202
        const val PHONE_ROUTE_REQUEST_CODE = 203
    }
}

internal fun phoneAudioAwaitingCustody(context: Context, container: app.solstone.observer.scaffold.ObserverRuntimeContainer?): Boolean =
    audioAwaitingCustody(context.cacheDir, context.filesDir, container?.inFlightAudioIds.orEmpty())

internal fun audioAwaitingCustody(cacheDir: File, filesDir: File, inFlight: Set<String>): Boolean {
    val legacy = File(cacheDir, "audio-source")
    if (legacy.exists() && (legacy.listFiles()?.isNotEmpty() != false)) return true
    val dir = File(filesDir, "audio-source")
    if (!dir.exists() || !dir.isDirectory) return false
    val attemptDirs = dir.listFiles()?.filter { it.isDirectory && it.name.startsWith("rec-") } ?: return true
    if (attemptDirs.isEmpty()) return false
    return attemptDirs.any { it.name !in inFlight && audioAttemptStillWaiting(it) }
}

internal fun audioAttemptStillWaiting(dir: File): Boolean {
    if (File(dir, "gap-loss").isFile) return false
    val record = File(dir, "record.txt").isFile
    val adts = File(dir, "capture.adts")
    val m4a = File(dir, "audio.m4a")
    val payload = (adts.isFile && adts.length() > 0L) || (m4a.isFile && m4a.length() > 0L)
    return record || payload
}

internal fun phoneGapStatus(
    context: Context,
    noticesMayShow: Boolean,
    nowEpochMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): PhoneGapStatus = liveGapStatus(context.filesDir, noticesMayShow, nowEpochMs, zone)

internal fun phoneMarkGapSeen(context: Context, lossIds: Set<String>, unknownKeys: Set<String>): Boolean {
    val directory = context.filesDir.resolve("gap").toPath()
    return GapNoticeStore(
        directory = directory,
        listener = phoneGapListener,
        materialExists = ownerMaterialExists(directory),
    ).markSeen(lossIds, unknownKeys)
}

internal fun coldPhoneStatus(filesDir: File, cacheDir: File, nowEpochMs: Long, zone: ZoneId): PhoneStatusModel {
    val gaps = coldGapStatus(filesDir, nowEpochMs, zone)
    return PhoneStatusModel(
        paired = coldPaired(filesDir),
        online = false,
        connecting = true,
        pendingCount = 0,
        hasContentPending = false,
        awaitingMarkConfirmation = false,
        recoveryCompleted = false,
        audioAwaitingCustody = audioAwaitingCustody(cacheDir, filesDir, emptySet()),
        gapLosses = gaps.losses,
        unknownPresent = gaps.unknownPresent,
        unknownUnseen = gaps.unknownUnseen,
        unseenUnknownKeys = gaps.unseenUnknownKeys,
        gateOpen = gaps.gateOpen,
        gapTechnicalDetails = gaps.technicalDetails,
        connectivityKnown = false,
    )
}

internal fun coldPaired(filesDir: File): Boolean {
    if (!File(filesDir, "pl/identity.tsv").isFile) return false
    val marker = PairingCommitMarker.parse(File(filesDir, "pl/pairing.commit"))
    return marker?.status == CommitMarkerStatus.COMMITTED
}

internal fun liveGapStatus(filesDir: File, noticesMayShow: Boolean, nowEpochMs: Long, zone: ZoneId): PhoneGapStatus {
    val snapshot = gapStore(filesDir).snapshot(zone) ?: return PhoneGapStatus(technicalDetails = "unreadable")
    val technical = formatGapTechnicalDetails(snapshot.rows, snapshot.conversion, nowEpochMs, zone) +
        if (snapshot.unknownItems.isEmpty()) "" else "\nunknown items kept=${snapshot.unknownItems.size} unseen=${snapshot.unknownItems.count { it !in snapshot.unknownSeen }}"
    if (!noticesMayShow || !snapshot.opened) return PhoneGapStatus(technicalDetails = technical)
    return gapStatusOf(snapshot, technical, gateOpen = true)
}

private fun coldGapStatus(filesDir: File, nowEpochMs: Long, zone: ZoneId): PhoneGapStatus {
    val snapshot = gapStore(filesDir).snapshot(zone) ?: return PhoneGapStatus(technicalDetails = "unreadable")
    val technical = formatGapTechnicalDetails(snapshot.rows, snapshot.conversion, nowEpochMs, zone) +
        if (snapshot.unknownItems.isEmpty()) "" else "\nunknown items kept=${snapshot.unknownItems.size} unseen=${snapshot.unknownItems.count { it !in snapshot.unknownSeen }}"
    if (!snapshot.opened) return PhoneGapStatus(technicalDetails = technical)
    return gapStatusOf(snapshot, technical, gateOpen = true)
}

private fun gapStatusOf(
    snapshot: app.solstone.core.spool.GapSnapshot,
    technical: String,
    gateOpen: Boolean,
): PhoneGapStatus {
    val losses = snapshot.rows.filter { it.kind == "loss" }.map { row ->
        PhoneGapLoss(row.id, row.capturedEpochMs, row.foundEpochMs, row.seen)
    }
    val unseenUnknown = snapshot.unknownItems.filter { it !in snapshot.unknownSeen }
    return PhoneGapStatus(
        losses = losses,
        unknownPresent = snapshot.unknownItems.isNotEmpty(),
        unknownUnseen = unseenUnknown.isNotEmpty(),
        unseenUnknownKeys = unseenUnknown,
        gateOpen = gateOpen,
        technicalDetails = technical,
    )
}

private fun gapStore(filesDir: File): GapNoticeStore {
    val directory = filesDir.resolve("gap").toPath()
    return GapNoticeStore(
        directory = directory,
        listener = phoneGapListener,
        materialExists = ownerMaterialExists(directory),
    )
}

private val phoneGapListener: (String, String, String, String) -> Unit = { kind, source, reason, material ->
    PhoneDiagLog.emit(DiagEvent.GapRow(kind, source, reason, material))
}
