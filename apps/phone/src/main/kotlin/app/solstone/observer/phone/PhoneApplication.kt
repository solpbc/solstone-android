// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.SystemClock
import app.solstone.core.diagnostics.DiagEvent
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.ReasonCode
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.spool.GapNoticeStore
import app.solstone.core.spool.formatGapTechnicalDetails
import app.solstone.core.spool.gapLossFactExists
import app.solstone.core.spool.ownerMaterialExists
import app.solstone.core.spool.payloadBytesExisted
import app.solstone.core.spool.screenIndexHasRealSample
import app.solstone.observer.formfactor.phone.PhoneGapStatus
import app.solstone.observer.formfactor.phone.PhoneIntakeNotificationModel
import app.solstone.observer.formfactor.phone.PhoneObserverWidgetModel
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.PhoneStatusOverlay
import app.solstone.observer.formfactor.phone.PhoneStatusSnapshot
import app.solstone.observer.formfactor.phone.applyStatusOverlay
import app.solstone.observer.formfactor.phone.derivePhoneIntakeNotification
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore
import app.solstone.observer.harness.SourceToggleResult
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.observer.harness.WishStoreState
import app.solstone.observer.scaffold.ObserverAppContainer
import app.solstone.observer.scaffold.ObserverApplication
import app.solstone.observer.scaffold.ObserverHostHooks
import app.solstone.observer.scaffold.ObserverRuntimeContainer
import app.solstone.platform.calendar.CalendarRuntimes
import app.solstone.platform.calendar.CalendarSession
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverNotification
import app.solstone.platform.identity.file.CommitMarkerStatus
import app.solstone.platform.identity.file.PairingCommitMarker
import app.solstone.platform.tilehost.SolstoneTileHost
import app.solstone.platform.tilehost.TileProcessSupport
import app.solstone.platform.work.DialDiagnostics
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.SyncWorker
import app.solstone.platform.work.authorizedPairing
import app.solstone.platform.work.installPushRegistration
import app.solstone.platform.work.observeAuthorizedPairing
import app.solstone.platform.work.openAuthorizedClient
import app.solstone.platform.work.segmentDestination
import app.solstone.platform.work.syncStores
import app.solstone.observer.phone.garmin.GarminGlowOffer
import java.io.File
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
), app.solstone.platform.work.KeyedSyncHost, app.solstone.platform.work.ImportUploadRunnerHost, app.solstone.platform.work.GlowWorkerHost, app.solstone.platform.calendar.CalendarWorkerHost, app.solstone.platform.obsidian.ObsidianWorkerHost, app.solstone.platform.screenshots.ScreenshotsWorkerHost, app.solstone.platform.folders.FoldersWorkerHost {
    override val keyedSyncEnabled: Boolean
        get() = keyedPairingEnabled

    override fun resetKeyedSources(): Boolean {
        if (!keyedSyncEnabled || AgeSignalGate.closed()) return false
        return restartSourcesForNewJournal(stopOnFailure = true) && !AgeSignalGate.closed()
    }

    override fun isDedicatedImportRunnerActiveOrPending(): Boolean =
        ImportUploadScheduler.isDedicatedImportRunnerActiveOrPending(this)

    override fun dedicatedImportThresholdBytes(instanceId: String): Long =
        ImportUploadScheduler.largeImportThresholdBytes(this, instanceId)

    internal val glow by lazy { PhoneGlow(this) }

    internal fun watchReady(): Boolean {
        if (!BuildConfig.GLOW || AgeSignalGate.closed()) return false
        runtime.container()
        return glow.awaitPairing()
    }

    /** A Garmin's message may be what started the app. This starts the rest of it, and doesn't wait. */
    internal fun garminOffer(): GarminGlowOffer? {
        if (!BuildConfig.GLOW || AgeSignalGate.closed()) return null
        runtime.container()
        return glow.garminOffer()
    }

    override fun pendingGlows() =
        if (BuildConfig.GLOW && !AgeSignalGate.closed() && glow.supported.value) glow.delivery.pending() else 0

    override fun glowsHeldForJournal() =
        BuildConfig.GLOW && !AgeSignalGate.closed() && glow.delivery.heldForJournal()

    override fun holdsBackGlows() =
        BuildConfig.GLOW && !AgeSignalGate.closed() &&
            (!glow.supported.value && glow.delivery.pending() > 0 || glow.delivery.holdsUnread())

    override fun hasRefusedGlows() =
        BuildConfig.GLOW && !AgeSignalGate.closed() && glow.delivery.hasRefusedConflicts()

    override fun deliverGlow(
        client: app.solstone.core.pl.PlHttpClient,
        fingerprint: String,
        onTakenIn: () -> Unit,
        current: () -> Boolean,
    ): app.solstone.core.observer.GlowResult {
        if (!BuildConfig.GLOW || AgeSignalGate.closed()) return app.solstone.core.observer.GlowResult.CLEAN
        runtime.container()
        return glow.deliver(client, fingerprint, onTakenIn, current)
    }

    private val sharedSourcesLazy = lazy { phoneSharedSources(this) }
    private val sourcesCatalogLazy = lazy { phoneSourcesCatalog(this) }
    private val tilePinsLazy = lazy { phoneTilePins(this) }
    internal val sharedSources: PhoneSharedSources get() = sharedSourcesLazy.value
    internal val sourcesCatalog: PhoneSourcesCatalog get() = sourcesCatalogLazy.value
    internal val tilePins: PhoneTilePins get() = tilePinsLazy.value
    private val connectivityTracker = JournalConnectivityTracker()
    private val connectivityDispatchLock = Any()
    private val localeRefreshTracker = LocaleRefreshTracker()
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

    internal lateinit var intake: PhoneIntakeController
        private set
    @Volatile private var earlyIntakeModel: PhoneIntakeNotificationModel =
        derivePhoneIntakeNotification(snapshot = null, fgsLive = false, desiredOn = false)
    @Volatile internal var sourceReadOverride: ((ObserverRuntimeContainer?) -> SourcesReadModel?)? = null

    private val nextPendingGlowId = AtomicLong(0L)
    private val pendingShortcutGlowState = MutableStateFlow<PendingShortcutGlow?>(null)
    internal val pendingShortcutGlow: StateFlow<PendingShortcutGlow?> = pendingShortcutGlowState.asStateFlow()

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

    internal fun noteExternalAudioStart(source: String) = intake.noteExternalAudioStart(source)

    internal fun audioStateForExternal(): ExternalAudioState = intake.audioStateForExternal()

    internal fun hasStoredWidgetStartRefusal(): Boolean =
        ::intake.isInitialized && intake.hasStoredWidgetStartRefusal()

    internal fun hasAudioOffNotice(): Boolean =
        ::intake.isInitialized && intake.hasAudioOffNotice()

    internal fun isWishStoreUnreadable(): Boolean =
        if (::intake.isInitialized) intake.isWishStoreUnreadable()
        else FileSourceWishStore(filesDir.resolve("source-wishes")).read() is WishStoreState.Unreadable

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
        if (::intake.isInitialized) {
            intake.onAgeGateClosed()
        } else {
            SharedPreferencesDesiredObservingStore(this).commitDesiredOff()
        }
        clearPendingShortcutGlow()
        notifyJournalConnectivity()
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
    private val statusListeners = CopyOnWriteArraySet<(PhoneStatusSnapshot) -> Unit>()

    internal fun addStatusListener(listener: (PhoneStatusSnapshot) -> Unit) {
        statusListeners += listener
    }

    internal fun removeStatusListener(listener: (PhoneStatusSnapshot) -> Unit) {
        statusListeners -= listener
    }

    override fun isIsolatedSecondaryProcess(): Boolean = TileProcessSupport.isTileProcess(this)

    private val phoneHostHooks = object : ObserverHostHooks {
        override val managesServiceNotification: Boolean = false

        override fun isOwnerStopped(): Boolean = ::intake.isInitialized && intake.isOwnerStopped()

        override fun onScreenOwnerStart() {
            if (::intake.isInitialized) intake.ownerStopped.clear()
        }

        override fun onScreenEnded(container: ObserverRuntimeContainer, defaultEndScreen: () -> Unit) {
            if (::intake.isInitialized) intake.onScreenSessionEnded(container) else defaultEndScreen()
        }

        override fun onOwnerResumed(container: ObserverRuntimeContainer, defaultResume: () -> Unit) {
            if (::intake.isInitialized) intake.handlePhoneResume(container) else defaultResume()
        }

        override fun calendarNeedsAttention(): Boolean =
            CalendarRuntimes.current?.ui?.readFailed == true

        override fun calendarHoldsBack(): Boolean =
            CalendarRuntimes.current?.holdsBack() == true

        override fun obsidianNeedsAttention(): Boolean {
            val ui = app.solstone.platform.obsidian.ObsidianRuntimes.current?.ui
            return ui != null && (
                ui.isChoiceUnsaved ||
                    app.solstone.platform.obsidian.isObsidianAttentionFault(ui.fault, enabled = ui.enabled) ||
                    (ui.enabled && ui.persistedReadFailure)
                )
        }

        override fun obsidianHasAccess(): Boolean =
            app.solstone.platform.obsidian.ObsidianRuntimes.current?.hasAccess() == true

        override fun obsidianPaused(): Boolean =
            app.solstone.platform.obsidian.ObsidianRuntimes.current?.isPaused() == true

        override fun obsidianCapability(): Boolean? =
            app.solstone.platform.obsidian.ObsidianRuntimes.current?.ui?.capability

        override fun obsidianHoldsBack(): Boolean =
            app.solstone.platform.obsidian.ObsidianRuntimes.current?.ui?.holdsBack == true

        override fun obsidianHasRefused(): Boolean =
            app.solstone.platform.obsidian.ObsidianRuntimes.current?.hasRefused() == true

        override fun screenshotsHasAccess(): Boolean =
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.hasAccess() == true

        override fun screenshotsPaused(): Boolean =
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.isPaused() == true

        override fun screenshotsCapability(): Boolean? =
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.ui?.capability

        override fun screenshotsHoldsBack(): Boolean =
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.holdsBack() == true

        override fun screenshotsHasRefused(): Boolean =
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.hasRefused() == true

        override fun foldersNeedsAttention(): Boolean =
            app.solstone.platform.folders.FoldersRuntimes.current?.registryStatus()?.anyNeedsAttention == true

        override fun foldersHasAccess(): Boolean =
            app.solstone.platform.folders.FoldersRuntimes.current?.registryStatus()?.allAccessOk != false

        override fun foldersPaused(): Boolean =
            app.solstone.platform.folders.FoldersRuntimes.current?.registryStatus()?.allPaused == true

        override fun foldersPending(): Int =
            app.solstone.platform.folders.FoldersRuntimes.current?.sealedPendingCount() ?: 0

        override fun foldersHasRefused(): Boolean =
            app.solstone.platform.folders.FoldersRuntimes.current?.hasRefusedItem() == true

        override fun foldersHoldBack(): Boolean =
            app.solstone.platform.folders.FoldersRuntimes.current?.holdsBack() == true
    }

    override fun hostHooks(): ObserverHostHooks = phoneHostHooks

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (isIsolatedSecondaryProcess()) {
            super.onConfigurationChanged(newConfig)
            return
        }
        super.onConfigurationChanged(newConfig)
        refreshPhoneNotificationChannels(this)
        if (::intake.isInitialized) {
            intake.refreshStopActionLabel()
            // The widget fits its lines to the text scale and bold-text setting, so a change to either
            // re-fits it; the host would otherwise redraw the old line set at the new size.
            intake.refreshWidgetAndUpdate()
        }
        if (sourcesCatalogLazy.isInitialized()) sourcesCatalog.refresh(force = false)
        PhoneShortcuts.refresh(this)
        notifyTileStateChanged()
        localeRefreshTracker.markRefreshed(localeKeyForConfig(newConfig))
    }

    internal fun onLocaleChangedBroadcast() {
        if (isIsolatedSecondaryProcess()) return
        val key = localeKeyForConfig(resources.configuration)
        if (!localeRefreshTracker.shouldRefreshForBroadcast(key)) return
        refreshPhoneNotificationChannels(this)
        PhoneShortcuts.refresh(this)
        notifyTileStateChanged()
    }

    internal fun resetLocaleRefreshTrackerForTest() {
        localeRefreshTracker.reset()
    }

    private fun localeKeyForConfig(config: Configuration): String =
        config.locales.toLanguageTags()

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
        earlyIntakeModel = derivePhoneIntakeNotification(snapshot = null, fgsLive = false, desiredOn = false)
        if (::intake.isInitialized) intake.resetCachedModelsForLocale()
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
        PhoneDiagLog.install(applicationContext.filesDir)
        if (BuildConfig.GLOW) glow.recover()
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
        refreshPhoneNotificationChannels(this)
        localeRefreshTracker.markRefreshed(localeKeyForConfig(resources.configuration))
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
        intake = PhoneIntakeController(
            app = this,
            applyWidgetPairing = ::widgetPairing,
            readStoredRefusal = ::storedRefusal,
            onStatusBacklogRead = ::onIntakeStatusBacklogRead,
            onNotifyTiles = ::notifyTileStateChanged,
        )
        intake.installServiceHooks()
        runtime.onContainerInitialized(::onContainerInitialized)
    }

    private fun widgetPairing(status: PhoneStatusModel): PhoneStatusModel {
        val ageGateClosed = AgeSignalGate.closed()
        if (!keyedSyncEnabled || ageGateClosed || status.paired) {
            return applyWidgetStatusOverlay(
                status = status,
                keyedSyncEnabled = keyedSyncEnabled,
                ageGateClosed = ageGateClosed,
                admissionAlive = false,
                savedOfflinePairing = false,
            )
        }
        val journal = syncStores(this).keyedJournal()
        val live = journal.observed.value
        val online = (live as? KeyedJournal.Admission)?.isAlive() == true
        val saved = live === KeyedJournal.Empty && journal.peekConfirmedPairing() != null
        return applyWidgetStatusOverlay(
            status = status,
            keyedSyncEnabled = keyedSyncEnabled,
            ageGateClosed = ageGateClosed,
            admissionAlive = online,
            savedOfflinePairing = saved,
        )
    }

    internal fun widgetModel(): PhoneObserverWidgetModel = intake.widgetModel()

    private fun storedRefusal(): Boolean {
        val stores = syncStores(applicationContext)
        val pairing = stores.identityMutator.currentPairingGeneration() ?: return false
        return stores.pairingRefusalStore?.refusedFor(pairing) == true
    }

    internal fun intakeModel(): PhoneIntakeNotificationModel =
        if (::intake.isInitialized) intake.cachedIntakeModel else earlyIntakeModel

    internal fun turnAudioOffFromWidget() = intake.turnAudioOffFromWidget()

    internal fun turnAudioOffFromExternal(source: String) = intake.turnAudioOffFromExternal(source)

    internal fun recordExternalAudioStartRefusal(
        reason: ReasonCode,
        error: String? = null,
        source: String? = null,
    ) = intake.recordExternalAudioStartRefusal(reason = reason, error = error, source = source)

    internal fun turnAudioOffFromApp() = intake.turnAudioOffFromApp()

    internal fun applyEffectiveCapture(ownerTurnedSourceOff: Boolean) =
        intake.applyEffectiveCapture(ownerTurnedSourceOff = ownerTurnedSourceOff)

    /** The owner turned [sourceId] on, it is saved, and its permission is there. */
    internal fun beginSource(sourceId: String, container: ObserverAppContainer) =
        intake.beginSource(sourceId, container)

    internal fun stopObserverFromNotification() = intake.stopObserverFromNotification()

    internal fun addStoreRecoveryListener(listener: () -> Unit) {
        if (::intake.isInitialized) intake.addStoreRecoveryListener(listener)
    }

    internal fun removeStoreRecoveryListener(listener: () -> Unit) {
        if (::intake.isInitialized) intake.removeStoreRecoveryListener(listener)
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
            ownerStopWitness = { intake.ownerStopped.stopWitness() },
            onSealed = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = { container.sources.refreshSubscribers() },
        ).onProcessStart()
        obsidianStopObservation?.close()
        obsidianStopObservation = intake.ownerStopped.observeStop {
            app.solstone.platform.obsidian.ObsidianRuntimes.current?.onPauseChanged()
        }
    }

    private var screenshotsStopObservation: AutoCloseable? = null
    private fun startScreenshotsSession(container: ObserverAppContainer) {
        if (app.solstone.platform.screenshots.ScreenshotsRuntimes.current != null) return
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
            ownerStopped = { intake.isOwnerStopped() },
            onSealed = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = { container.sources.refreshSubscribers() },
            isTurnedOff = { container.sources.isReadAndNotOn(app.solstone.core.sources.SCREENSHOTS_STREAM) },
        ).onProcessStart()
        screenshotsStopObservation?.close()
        screenshotsStopObservation = intake.ownerStopped.observeStop {
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.onPauseChanged()
        }
    }

    private var foldersStopObservation: AutoCloseable? = null
    private fun startFoldersSession(container: ObserverAppContainer) {
        if (app.solstone.platform.folders.FoldersRuntimes.current != null) return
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
            ownerStopped = { intake.isOwnerStopped() || container.sources.storeUnreadable },
            switchesUnreadable = { container.sources.storeUnreadable },
            onQueued = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = { container.sources.refreshSubscribers() },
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
        foldersStopObservation = intake.ownerStopped.observeStop {
            app.solstone.platform.folders.FoldersRuntimes.current?.onPauseChanged()
        }
    }

    private var calendarStopObservation: AutoCloseable? = null
    private fun startCalendarSession(container: ObserverAppContainer) {
        if (CalendarRuntimes.current != null) return
        CalendarSession(
            context = this,
            database = container.persistenceDatabase(),
            spoolDir = container.spoolDirectory(),
            permission = {
                checkSelfPermission(android.Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            },
            wishOn = {
                !intake.isOwnerStopped() && container.sources.snapshot().sources.any { it.sourceId == CALENDAR_STREAM && it.wish == SourceWish.On }
            },
            setEnabled = { on ->
                val result = container.sources.setWish(CALENDAR_STREAM, if (on) SourceWish.On else SourceWish.Off)
                val accepted = result is SourceToggleResult.Applied || result is SourceToggleResult.AwaitingObserver
                if (accepted && on) intake.ownerStopped.clear()
                accepted
            },
            onSealed = { SyncScheduler.enqueueFollowUp(this, phoneSpec.stream) },
            onChanged = { container.sources.refreshSubscribers() },
            gaps = gapStore(filesDir),
        )
        CalendarRuntimes.current?.onProcessStart()
        calendarStopObservation?.close()
        // The stop itself reaches calendar from the action that records it.
        calendarStopObservation = intake.ownerStopped.observeStop {
            if (!intake.isOwnerStopped()) CalendarRuntimes.current?.onResume()
        }
    }

    private val pairingFollowExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-pairing-follow").apply { isDaemon = true }
    }
    private val pairingFollowLock = Any()
    private val pairingFollowGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var pairingFollowHandle: app.solstone.core.identity.SubscriptionHandle? = null

    /**
     * What this process knows about unknown-journal sightings is about one pairing, and does not
     * outlive it, whichever surface changed it. When the active pairing (legacy or keyed) commits
     * to a different journal instance, review-staged imports and upload sessions from the prior
     * journal reset back to pending so they deliver cleanly to the new journal without ever
     * querying Journal B with Journal A's `import_id`.
     */
    private fun followPairing() {
        val stores = syncStores(applicationContext)
        val prior = synchronized(pairingFollowLock) {
            pairingFollowHandle.also { pairingFollowHandle = null }
        }
        prior?.cancel()
        val generation = pairingFollowGeneration.incrementAndGet()
        val handle = installPairingFollower(
            publisher = stores.publisher,
            observeAuthorized = { onChange -> stores.observeAuthorizedPairing(onChange) },
            activeInstanceId = { stores.segmentDestination(applicationContext, loadOffline = true).instanceId },
            onLegacySnapshot = { snapshot -> DialDiagnostics.sightings.followPairing(snapshot) },
            dispatch = { task -> pairingFollowExecutor.execute(task) },
            isGenerationCurrent = { pairingFollowGeneration.get() == generation },
            resetImportsForInstance = { instanceId ->
                val importStore = ImportIntake.get(applicationContext).store
                importStore.resetReviewItemsForInstanceChange(instanceId)
                importStore.resetUploadSessionsForInstanceChange(instanceId)
            },
        )
        synchronized(pairingFollowLock) {
            if (pairingFollowGeneration.get() == generation) {
                pairingFollowHandle = handle
            } else {
                handle.cancel()
            }
        }
    }

    internal fun stopFollowingPairingForTest() {
        pairingFollowGeneration.incrementAndGet()
        val handle = synchronized(pairingFollowLock) {
            pairingFollowHandle.also { pairingFollowHandle = null }
        }
        handle?.cancel()
        runCatching {
            pairingFollowExecutor.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun onContainerInitialized(container: ObserverRuntimeContainer) {
        sharedSources // Restore or retire the pairing-bound view before showing the shell.
        sourcesCatalog // Subscribe to pairing/confirmation changes before showing the shell.
        tilePins // Restore or clear the pairing's stored pin list before showing the shell.
        notifyJournalConnectivity()
        followPairing()
        if (BuildConfig.GLOW) glow.follow()
        intake.onContainerInitialized(container)
        (container as? ObserverAppContainer)?.let { app ->
            startCalendarSession(app)
            startObsidianSession(app)
            startScreenshotsSession(app)
            startFoldersSession(app)
        }
        intake.refreshWidgetAndUpdate()
    }

    internal fun notifyJournalConnectivity(
        statusOnline: Boolean? = null,
        advertisedSources: String? = null,
    ) {
        if (statusOnline == null &&
            !sharedSourcesLazy.isInitialized() &&
            !tilePinsLazy.isInitialized() &&
            !sourcesCatalogLazy.isInitialized()
        ) {
            return
        }
        val stores = syncStores(this)
        synchronized(connectivityDispatchLock) {
            val snapshot = PhoneJournalTestHooks.pairingSnapshotOverride ?: stores.publisher.currentSnapshot()
            val legacyFp = activeLegacyPairingFingerprint(snapshot) { pairing ->
                stores.pairingRefusalStore?.refusedFor(pairing) == true
            }
            val keyedAlive = keyedSyncEnabled &&
                (stores.keyedJournal().observed.value as? KeyedJournal.Admission)?.isAlive() == true
            val effectiveOnline = connectivityTracker.update(
                currentLegacyPairingFingerprint = legacyFp,
                legacyStatusOnline = statusOnline,
                keyedSyncEnabled = keyedSyncEnabled,
                ageGateClosed = AgeSignalGate.closed(),
                keyedAdmissionAlive = keyedAlive,
            ) ?: return
            if (sharedSourcesLazy.isInitialized()) sharedSources.update(effectiveOnline, advertisedSources)
            if (tilePinsLazy.isInitialized()) tilePins.onConnectivityChanged(effectiveOnline)
            if (sourcesCatalogLazy.isInitialized()) sourcesCatalog.onConnectivityChanged(effectiveOnline)
        }
    }

    internal fun notifyKeyedConnectivityChanged() {
        notifyJournalConnectivity()
        if (::intake.isInitialized) intake.refreshWidgetAndUpdate()
    }

    /** Draws the widget again as it stands, for a tap that changed nothing. */
    internal fun redrawWidget() = intake.redrawWidget()

    @Synchronized
    internal fun refreshWidgetModel(
        container: ObserverRuntimeContainer? = runtime.containerIfInitialized,
        readSources: (() -> SourcesReadModel?)? = null,
    ) {
        if (readSources != null) {
            intake.refreshIntakeAndWidget(container = container, readSources = readSources)
        } else {
            intake.refreshIntakeAndWidget(container = container)
        }
    }

    private fun onIntakeStatusBacklogRead(
        snapshot: PhoneStatusSnapshot?,
        model: PhoneStatusModel,
        readModel: SourcesReadModel?,
    ) {
        if (snapshot != null) {
            statusListeners.forEach { listener -> runCatching { listener(snapshot) } }
        }
        val container = runtime.containerIfInitialized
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
        notifyJournalConnectivity(statusOnline = model.online, advertisedSources = advertised)
    }

}

internal fun applyWidgetStatusOverlay(
    status: PhoneStatusModel,
    keyedSyncEnabled: Boolean,
    ageGateClosed: Boolean,
    admissionAlive: Boolean,
    savedOfflinePairing: Boolean,
): PhoneStatusModel {
    if (!keyedSyncEnabled || ageGateClosed || status.paired) return status
    return status.applyStatusOverlay(
        PhoneStatusOverlay(
            admissionActive = admissionAlive,
            admissionPairedOffline = savedOfflinePairing,
        ),
    )
}

internal fun activeLegacyPairingFingerprint(
    snapshot: PairingGraphSnapshot?,
    isRefused: (PairingGeneration) -> Boolean,
): String? {
    val committed = snapshot as? PairingGraphSnapshot.Committed ?: return null
    if (committed.home.state == IdentityState.REVOKED) return null
    if (isRefused(committed.pairing)) return null
    return committed.pairing.clientCertFingerprint
}

internal fun isJournalConnectivityOnline(
    statusOnline: Boolean,
    keyedSyncEnabled: Boolean,
    ageGateClosed: Boolean,
    keyedAdmissionAlive: Boolean,
): Boolean = !ageGateClosed && (statusOnline || (keyedSyncEnabled && keyedAdmissionAlive))

internal class JournalConnectivityTracker {
    private var lastLegacyPairingFingerprint: String? = null
    private var lastLegacyStatusOnline: Boolean? = null

    /**
     * Computes effective connectivity for the journal clients, or `null` when a legacy pairing is
     * active (with no live keyed admission and open age gate) whose backlog status has not yet been
     * observed — avoiding a synthetic `false` on cold start or legacy re-pair.
     */
    @Synchronized
    fun update(
        currentLegacyPairingFingerprint: String?,
        legacyStatusOnline: Boolean? = null,
        keyedSyncEnabled: Boolean,
        ageGateClosed: Boolean,
        keyedAdmissionAlive: Boolean,
    ): Boolean? {
        if (currentLegacyPairingFingerprint == null) {
            lastLegacyPairingFingerprint = null
            lastLegacyStatusOnline = null
        } else if (legacyStatusOnline != null) {
            lastLegacyPairingFingerprint = currentLegacyPairingFingerprint
            lastLegacyStatusOnline = legacyStatusOnline
        } else if (lastLegacyPairingFingerprint != currentLegacyPairingFingerprint) {
            lastLegacyPairingFingerprint = currentLegacyPairingFingerprint
            lastLegacyStatusOnline = null
        }
        if (ageGateClosed) return false
        if (keyedSyncEnabled && keyedAdmissionAlive) return true
        if (currentLegacyPairingFingerprint == null) return false
        return lastLegacyStatusOnline?.let { legacyOnline ->
            isJournalConnectivityOnline(
                statusOnline = legacyOnline,
                keyedSyncEnabled = keyedSyncEnabled,
                ageGateClosed = false,
                keyedAdmissionAlive = false,
            )
        }
    }
}

internal fun refreshPhoneNotificationChannels(context: Context) {
    ObserverNotification.ensureChannel(context)
    JournalPushPoster(context).renameChannelIfPresent()
    ImportUploadNotification.renameChannelIfPresent(context)
    ExportDownloadNotification.renameChannelIfPresent(context)
}

internal class LocaleRefreshTracker {
    private var lastRefreshedKey: String? = null

    @Synchronized
    fun markRefreshed(localeKey: String) {
        lastRefreshedKey = localeKey
    }

    @Synchronized
    fun shouldRefreshForBroadcast(localeKey: String): Boolean {
        if (lastRefreshedKey == localeKey) return false
        lastRefreshedKey = localeKey
        return true
    }

    @Synchronized
    fun reset() {
        lastRefreshedKey = null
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

/** A recording that recovery couldn't put together, kept after it noted the loss. It won't go by itself. */
internal fun recordingSetAside(filesDir: File): Boolean =
    listOf("audio-source" to "rec-", "audio-source/legacy" to "", "screen-source" to "rec-").any { (source, prefix) ->
        anyRecordingFolder(File(filesDir, source), prefix) { gapLossFactExists(it.toPath()) }
    }

/**
 * A screen recording kept with no loss noted. Recovery tries it again at the next start, so it is
 * neither set aside nor waiting to sync. A folder with no frame in it holds no recording.
 */
internal fun screenRecordingKept(filesDir: File, inFlight: Set<String>): Boolean =
    anyRecordingFolder(File(filesDir, "screen-source"), "rec-") { dir ->
        dir.name !in inFlight && !gapLossFactExists(dir.toPath()) &&
            runCatching { screenRecordingExisted(dir) }.getOrDefault(true)
    }

private fun screenRecordingExisted(dir: File): Boolean {
    if (payloadBytesExisted(File(dir, "screen.mp4").length())) return true
    val index = File(dir, "samples.idx")
    return index.isFile && screenIndexHasRealSample(index.readText())
}

/** True too when [source] can't be listed: what it keeps is then unknown. */
private fun anyRecordingFolder(source: File, prefix: String, test: (File) -> Boolean): Boolean {
    if (!source.exists()) return false
    val kept = source.listFiles() ?: return true
    return kept.any { it.isDirectory && it.name.startsWith(prefix) && test(it) }
}

/** Unrecoverable Garmin watch audio fragments set aside under `garmin_slabs/dev_<id>/aside_seg_<...>`. */
internal fun garminSlabSetAside(noBackupFilesDir: File?): Boolean {
    if (noBackupFilesDir == null) return false
    val slabs = File(noBackupFilesDir, "garmin_slabs")
    if (!slabs.exists()) return false
    val devices = slabs.listFiles() ?: return true
    return devices.any { dev ->
        if (!dev.isDirectory || !dev.name.startsWith("dev_")) return@any false
        val entries = dev.listFiles() ?: return@any true
        entries.any { it.name.startsWith("aside_seg_") }
    }
}

internal fun phoneGapStatus(
    context: Context,
    container: app.solstone.observer.scaffold.ObserverRuntimeContainer? = null,
    nowEpochMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): PhoneGapStatus = liveGapStatus(
    context.filesDir,
    nowEpochMs,
    zone,
    garminInbox(context).aside().size,
    container?.inFlightScreenIds.orEmpty(),
    context.noBackupFilesDir,
)

internal fun coldPhoneStatus(
    filesDir: File,
    cacheDir: File,
    nowEpochMs: Long,
    zone: ZoneId,
    unreadableSwitches: WishStoreState.Unreadable? = null,
    damagedGlows: Int = 0,
    noBackupFilesDir: File? = null,
): PhoneStatusModel {
    val gaps = liveGapStatus(filesDir, nowEpochMs, zone, damagedGlows, noBackupFilesDir = noBackupFilesDir)
    return PhoneStatusModel(
        paired = coldPaired(filesDir),
        online = false,
        connecting = true,
        pendingCount = 0,
        hasContentPending = false,
        awaitingMarkConfirmation = false,
        recoveryCompleted = false,
        audioAwaitingCustody = audioAwaitingCustody(cacheDir, filesDir, emptySet()),
        unknownPresent = gaps.unknownPresent,
        holdsBack = gaps.recordingKept,
        gapTechnicalDetails = gaps.technicalDetails,
        connectivityKnown = false,
        unreadableSwitches = unreadableSwitches,
    )
}

internal fun coldPaired(filesDir: File): Boolean {
    if (!File(filesDir, "pl/identity.tsv").isFile) return false
    val marker = PairingCommitMarker.parse(File(filesDir, "pl/pairing.commit"))
    return marker?.status == CommitMarkerStatus.COMMITTED
}

/**
 * [damagedGlows]: pieces of a Garmin's glows that no journal could take. While one is kept, or a
 * recording is, not everything is in the journal. [screensInFlight] are still being recorded or saved.
 */
internal fun liveGapStatus(
    filesDir: File,
    nowEpochMs: Long,
    zone: ZoneId,
    damagedGlows: Int = 0,
    screensInFlight: Set<String> = emptySet(),
    noBackupFilesDir: File? = null,
): PhoneGapStatus {
    val recordingKept = screenRecordingKept(filesDir, screensInFlight)
    val snapshot = gapStore(filesDir).snapshot(zone)
        ?: return PhoneGapStatus(unknownPresent = true, technicalDetails = "unreadable", recordingKept = recordingKept)
    val technical = formatGapTechnicalDetails(snapshot.rows, snapshot.conversion, nowEpochMs, zone) +
        if (snapshot.unknownItems.isEmpty()) "" else "\nunknown items kept=${snapshot.unknownItems.size}"
    return PhoneGapStatus(
        unknownPresent = snapshot.unknownItems.isNotEmpty() ||
            damagedGlows > 0 ||
            recordingSetAside(filesDir) ||
            garminSlabSetAside(noBackupFilesDir),
        technicalDetails = technical,
        recordingKept = recordingKept,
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

internal val phoneGapListener: (String, String, String, String) -> Unit = { kind, source, reason, material ->
    PhoneDiagLog.emit(DiagEvent.GapRow(kind, source, reason, material))
}

internal fun installPairingFollower(
    publisher: app.solstone.core.identity.PairingPublisher,
    observeAuthorized: ((() -> Unit) -> app.solstone.core.identity.SubscriptionHandle),
    activeInstanceId: () -> String?,
    onLegacySnapshot: (app.solstone.core.identity.PairingGraphSnapshot) -> Unit,
    dispatch: (Runnable) -> Unit,
    isGenerationCurrent: () -> Boolean,
    resetImportsForInstance: (String) -> Unit,
): app.solstone.core.identity.SubscriptionHandle {
    fun scheduleReset() {
        if (!isGenerationCurrent()) return
        dispatch(
            Runnable {
                if (!isGenerationCurrent()) return@Runnable
                runCatching {
                    val instanceId = activeInstanceId() ?: return@Runnable
                    if (!isGenerationCurrent()) return@Runnable
                    resetImportsForInstance(instanceId)
                }
            },
        )
    }

    onLegacySnapshot(publisher.currentSnapshot())
    scheduleReset()
    val sightingsHandle = publisher.subscribe { next ->
        onLegacySnapshot(next)
    }
    val authorizedHandle = observeAuthorized {
        scheduleReset()
    }
    return app.solstone.core.identity.SubscriptionHandle {
        sightingsHandle.cancel()
        authorizedHandle.cancel()
    }
}
