// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.sources.SOURCES_WITHOUT_OBSERVER
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneIntakeNotificationModel
import app.solstone.observer.formfactor.phone.PhoneObserverWidgetModel
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.PhoneStatusSnapshot
import app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome
import app.solstone.observer.formfactor.phone.STATUS_UNAVAILABLE
import app.solstone.observer.formfactor.phone.derivePhoneIntakeNotification
import app.solstone.observer.formfactor.phone.encodePhoneRoute
import app.solstone.observer.formfactor.phone.presentAudioOffNotice
import app.solstone.observer.formfactor.phone.renderPhoneObserverWidget
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.ObserverStartMode
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceToggleResult
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.observer.harness.WishSaveOutcome
import app.solstone.observer.harness.WishStoreState
import app.solstone.observer.harness.screenEnded
import app.solstone.observer.scaffold.ForegroundSourceActivation
import app.solstone.observer.scaffold.ObserverAppContainer
import app.solstone.observer.scaffold.ObserverRuntimeContainer
import app.solstone.observer.scaffold.captureSourceIdentities
import app.solstone.platform.calendar.CalendarRuntimes
import app.solstone.platform.fgs.AndroidPermissionStatusReader
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.CaptureWishRead
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverForegroundService.ObserverIntakeStartHandler
import app.solstone.platform.fgs.ObserverForegroundService.ObserverWidgetStartHandler
import app.solstone.platform.fgs.ObserverNotification
import app.solstone.platform.fgs.ObserverNotificationDecorator
import app.solstone.platform.fgs.captureForegroundTypeForSourceId
import app.solstone.platform.fgs.capturePermission
import app.solstone.platform.fgs.effectiveCapturePlan
import app.solstone.platform.fgs.shouldOfferStartAction
import app.solstone.platform.folders.FoldersRuntimes
import app.solstone.platform.obsidian.ObsidianRuntimes
import app.solstone.platform.screenshots.ScreenshotsRuntimes
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Single owner of phone recording-control state, transitions, notifications, and widget refreshes.
 *
 * Consolidates all phone recording switches, stop/resume flows, permission reconciliation,
 * cold/warm wish-store reads, and notification/widget publication behind one controller so the
 * in-app shell, notification actions, home-screen widget, Quick Settings tile, shortcuts, and age
 * gate cannot drift out of agreement.
 */
internal class PhoneIntakeController(
    private val app: PhoneApplication,
    private val applyWidgetPairing: (PhoneStatusModel) -> PhoneStatusModel,
    private val readStoredRefusal: () -> Boolean,
    private val onStatusBacklogRead: (PhoneStatusSnapshot?, PhoneStatusModel, SourcesReadModel?) -> Unit,
    private val onNotifyTiles: () -> Unit,
) {
    val ownerStopped = OwnerStoppedStore(app.applicationContext)
    val desiredStore = SharedPreferencesDesiredObservingStore(app.applicationContext)
    val audioOffNotices = PhoneAudioOffNoticeStore(app.applicationContext)
    val widgetStartOutcomes = PhoneWidgetStartOutcomeStore(app.applicationContext)
    val permissionRequests = CapturePermissionRequestStore(app.applicationContext)
    val wishStore = FileSourceWishStore(app.filesDir.resolve("source-wishes"))
    val widgetCoordinator = PhoneWidgetCoordinator(app.applicationContext)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val storeRecoveryListeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile var cachedWidgetModel: PhoneObserverWidgetModel = emptyWidgetModel()
        private set
    @Volatile var cachedIntakeModel: PhoneIntakeNotificationModel = derivePhoneIntakeNotification(
        snapshot = null,
        fgsLive = false,
        desiredOn = false,
    )
        private set
    @Volatile var inactiveNotificationRequested: Boolean = false
        private set
    @Volatile var suppressInactiveReplacement: Boolean = false
        private set
    @Volatile private var wasForegroundLive: Boolean = false
    @Volatile private var pendingExternalAudioStartSource: String? = null
    @Volatile private var pendingExternalAudioStartAtMs: Long = 0L

    fun resetCachedModelsForLocale() {
        cachedWidgetModel = emptyWidgetModel()
        cachedIntakeModel = derivePhoneIntakeNotification(snapshot = null, fgsLive = false, desiredOn = false)
    }

    fun addStoreRecoveryListener(listener: () -> Unit) {
        storeRecoveryListeners += listener
    }

    fun removeStoreRecoveryListener(listener: () -> Unit) {
        storeRecoveryListeners -= listener
    }

    fun notifyStoreRecoveryListeners() {
        val dispatch = {
            storeRecoveryListeners.forEach { listener -> runCatching { listener() } }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch()
        } else {
            mainHandler.post(dispatch)
        }
    }

    fun installServiceHooks() {
        ObserverForegroundService.captureWishRead = ::readCaptureWishState
        ObserverNotification.decorator = ObserverNotificationDecorator(::decorateObserverNotification)
        ObserverNotification.startAction = startCaptureAction(app.applicationContext, isRunning = false, hasEnabledSources = false)
        val stopPendingIntent = PendingIntent.getBroadcast(
            app.applicationContext,
            STOP_CAPTURE_REQUEST_CODE,
            Intent(app.applicationContext, PhoneObserverStopReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        ObserverNotification.stopAction = Notification.Action.Builder(0, ObserverNotification.TEXT_STOP, stopPendingIntent).build()
        ObserverForegroundService.onForegroundChanged = ::onForegroundChanged
        // PhoneApplication.onConfigurationChanged runs first in this process and refreshes
        // channels, stop-action labels, widget state, and notification 101 with live attention state.
        ObserverForegroundService.onConfigurationChangedHandler = {}
        ObserverForegroundService.intakeStartHandler = object : ObserverIntakeStartHandler {
            override fun onIntakeStartedWithoutObserver() = this@PhoneIntakeController.onIntakeStartedWithoutObserver()
            override fun onIntakeStarted() = this@PhoneIntakeController.onIntakeStarted()
            override fun onIntakeStartRefused(reason: ReasonCode) = this@PhoneIntakeController.onIntakeStartRefused(reason)
        }
        ObserverForegroundService.widgetStartHandler = object : ObserverWidgetStartHandler {
            override fun onForegroundServiceStarted(sourceId: String) = this@PhoneIntakeController.onForegroundServiceStarted(sourceId)
            override fun onForegroundServiceStartRefused(sourceId: String, reason: ReasonCode) =
                this@PhoneIntakeController.onForegroundServiceStartRefused(sourceId, reason)
        }
    }

    fun onContainerInitialized(container: ObserverRuntimeContainer) {
        inactiveNotificationRequested = false
        wasForegroundLive = ObserverForegroundService.heldCaptureForegroundTypes != null
        widgetCoordinator.resetDedupe()
        (container as? ObserverAppContainer)?.let { appContainer ->
            appContainer.sources.onStoreReadAgain = { onStoreReadAgain(appContainer) }
        }
        container.controller.onEffectiveCaptureEmpty = {
            applyEffectiveCapture(ownerTurnedSourceOff = false)
        }
        if (widgetStartOutcomes.read() is PhoneWidgetStartOutcome.Refused) {
            container.controller.recordStartRefusal()
        }
        container.setBackgroundStatusRefreshListener {
            widgetCoordinator.refreshAndUpdateIfChanged {
                refreshIntakeAndWidget(container)
                cachedWidgetModel
            }
        }
        container.sources.subscribe {
            refreshWidgetAndUpdate()
        }
    }

    fun isOwnerStopped(): Boolean = ownerStopped.ownerStopped()

    fun hasStoredWidgetStartRefusal(): Boolean =
        widgetStartOutcomes.read() is PhoneWidgetStartOutcome.Refused

    fun hasAudioOffNotice(): Boolean =
        audioOffNotices.read() != ReasonCode.NONE

    fun isWishStoreUnreadable(): Boolean {
        val container = app.runtime.containerIfInitialized
        if (container != null) return container.sources.storeUnreadable
        return wishStore.read() is WishStoreState.Unreadable
    }

    fun readWishStoreState(): WishStoreState = wishStore.read()

    fun readCaptureWishState(): CaptureWishRead {
        val container = app.runtime.containerIfInitialized
        val baseTypes: Set<CaptureForegroundType> = if (container != null) {
            if (container.sources.storeUnreadable) return CaptureWishRead.Unreadable
            container.sources.snapshot().sources
                .filter { it.wish == SourceWish.On }
                .mapNotNull { captureForegroundTypeForSourceId(it.sourceId) }
                .toCollection(linkedSetOf())
        } else {
            when (val read = wishStore.read()) {
                is WishStoreState.Unreadable -> return CaptureWishRead.Unreadable
                WishStoreState.Absent -> emptySet()
                is WishStoreState.Loaded -> {
                    val set = linkedSetOf<CaptureForegroundType>()
                    if (read.wishes["audio"] == SourceWish.On) set.add(CaptureForegroundType.MICROPHONE)
                    if (read.wishes["location"] == SourceWish.On) set.add(CaptureForegroundType.LOCATION)
                    if (read.wishes["camera"] == SourceWish.On) set.add(CaptureForegroundType.CAMERA)
                    set
                }
            }
        }
        val types = if (ObserverForegroundService.isSessionPromotable()) {
            baseTypes + CaptureForegroundType.MEDIA_PROJECTION
        } else {
            baseTypes
        }
        return CaptureWishRead.Readable(types)
    }

    fun noteExternalAudioStart(source: String) {
        pendingExternalAudioStartAtMs = SystemClock.elapsedRealtime()
        pendingExternalAudioStartSource = source
    }

    private fun takeExternalAudioStartSource(): String {
        val source = pendingExternalAudioStartSource
        val atMs = pendingExternalAudioStartAtMs
        pendingExternalAudioStartSource = null
        return resolveExternalAudioTriggerSource(source, atMs, SystemClock.elapsedRealtime())
    }

    fun audioMicHeld(): Boolean =
        ObserverForegroundService.heldCaptureForegroundTypes?.contains(CaptureForegroundType.MICROPHONE) == true

    fun audioStateForExternal(): ExternalAudioState =
        ExternalAudioState(
            fgsLive = ObserverForegroundService.heldCaptureForegroundTypes != null,
            micHeld = audioMicHeld(),
            audioWishOn = widgetModel().audioWishOn,
            switchesUnreadable = isWishStoreUnreadable(),
        )

    fun widgetModel(): PhoneObserverWidgetModel {
        if (app.runtime.containerIfInitialized != null) return cachedWidgetModel
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val coldRead = wishStore.read()
        val unreadable = coldRead as? WishStoreState.Unreadable
        val status = coldPhoneStatus(
            app.filesDir,
            app.cacheDir,
            now,
            zone,
            unreadable,
            garminInbox(app).aside().size,
            noBackupFilesDir = app.noBackupFilesDir,
        ).copy(
            awaitingMarkConfirmation = runCatching { phoneAwaitingMarkConfirmation(app) }.getOrDefault(false),
            refused = runCatching { readStoredRefusal() }.getOrDefault(false),
        )
        val readModel = if (unreadable != null) {
            coldUnreadableReadModel(unreadable, paired = status.paired)
        } else {
            SourcesReadModel(
                observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
                sources = emptyList(),
            )
        }
        return renderPhoneObserverWidget(
            readModel = readModel,
            statusModel = applyWidgetPairing(status),
            startOutcome = widgetStartOutcomes.read(),
            notice = audioOffNotices.read(),
            keptCurrent = ObserverForegroundService.heldCaptureForegroundTypes != null,
            micHeld = audioMicHeld(),
        )
    }

    fun redrawWidget() = widgetCoordinator.updateAll()

    fun refreshWidgetAndUpdate() {
        widgetCoordinator.refreshAndUpdateAll {
            refreshIntakeAndWidget()
            cachedWidgetModel
        }
    }

    fun refreshStopActionLabel() {
        ObserverNotification.stopAction?.let { action ->
            ObserverNotification.stopAction = Notification.Action.Builder(0, ObserverNotification.TEXT_STOP, action.actionIntent).build()
        }
    }

    private fun onForegroundChanged(live: Boolean) {
        // Clear stored start refusal when the foreground service freshly enters live capture,
        // not when an already-live service narrows its mask back (e.g. to location after a
        // failed audio wish save).
        val enteredLive = live && !wasForegroundLive
        wasForegroundLive = live
        if (enteredLive) {
            widgetStartOutcomes.clear()
        }
        if (!live && suppressInactiveReplacement) {
            suppressInactiveReplacement = false
            inactiveNotificationRequested = false
        } else {
            inactiveNotificationRequested = !live
        }
        refreshWidgetAndUpdate()
    }

    private fun ownerAskedToStartFromNotification() {
        PhoneDiagLog.appendRaw("kind=intake action=start from=notification")
        ownerStopped.clear()
        audioOffNotices.clear()
    }

    private fun onIntakeStartedWithoutObserver() {
        ownerAskedToStartFromNotification()
        widgetStartOutcomes.clear()
        app.runtime.container()
        refreshWidgetAndUpdate()
    }

    private fun onIntakeStarted() {
        ownerAskedToStartFromNotification()
        val readiness = app.runtime.container().controller.startWhenAlreadyForeground()
        if (!readiness.allowed) return onIntakeStartRefused(readiness.blockers.first())
        widgetStartOutcomes.clear()
        refreshWidgetAndUpdate()
    }

    private fun onIntakeStartRefused(reason: ReasonCode) {
        PhoneDiagLog.appendRaw("kind=intake action=start_refused reason=${reason.name} from=notification")
        if (reason == ReasonCode.WISH_STORE_UNREADABLE) {
            cachedIntakeModel = unreadableIntakeNotificationModel()
            inactiveNotificationRequested = true
            refreshWidgetAndUpdate()
            return
        }
        app.runtime.container().controller.recordStartRefusal()
        widgetStartOutcomes.recordRefusal(reason)
        refreshWidgetAndUpdate()
    }

    private fun onForegroundServiceStarted(sourceId: String) {
        val triggerSource = takeExternalAudioStartSource()
        PhoneDiagLog.appendRaw("kind=source id=$sourceId wish=on from=$triggerSource")
        val container = app.runtime.container()
        when (val activation = container.activateSourceWhenAlreadyForeground(sourceId, onWishCommitted = { ownerStopped.clear() })) {
            is ForegroundSourceActivation.Actuated -> when (activation.result) {
                SourceToggleResult.Applied,
                SourceToggleResult.AwaitingObserver,
                -> {
                    widgetStartOutcomes.clear()
                    if (sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID) {
                        audioOffNotices.clear()
                    }
                }
                is SourceToggleResult.NotSaved -> {
                    // OwnerStoppedStore stays untouched. If another source (e.g. location) is live,
                    // narrow the mask back to drop microphone; otherwise stop FGS without suppressing
                    // Notification 102 so the failure surfaces honestly.
                    if (container.sources.storeUnreadable) {
                        cachedIntakeModel = unreadableIntakeNotificationModel()
                        inactiveNotificationRequested = true
                    } else {
                        widgetStartOutcomes.recordRefusal(ReasonCode.AUDIO_START_FAILED)
                    }
                    applyEffectiveCapture(ownerTurnedSourceOff = false, suppressInactiveOnStop = false)
                }
                else -> Unit
            }
            is ForegroundSourceActivation.StartRefused -> {
                if (activation.reason == ReasonCode.WISH_STORE_UNREADABLE) {
                    cachedIntakeModel = unreadableIntakeNotificationModel()
                    inactiveNotificationRequested = true
                    applyEffectiveCapture(ownerTurnedSourceOff = false, suppressInactiveOnStop = false)
                } else {
                    widgetStartOutcomes.recordRefusal(activation.reason)
                    applyEffectiveCapture(ownerTurnedSourceOff = false, suppressInactiveOnStop = false)
                    container.controller.recordStartRefusal()
                }
            }
        }
        refreshWidgetAndUpdate()
    }

    private fun onForegroundServiceStartRefused(sourceId: String, reason: ReasonCode) {
        takeExternalAudioStartSource()
        if (reason == ReasonCode.WISH_STORE_UNREADABLE) {
            cachedIntakeModel = unreadableIntakeNotificationModel()
            inactiveNotificationRequested = true
            refreshWidgetAndUpdate()
            return
        }
        app.runtime.containerIfInitialized?.controller?.recordStartRefusal()
        widgetStartOutcomes.recordRefusal(reason)
        refreshWidgetAndUpdate()
    }

    fun recordExternalAudioStartRefusal(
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
        ObserverForegroundService.postAttentionNotification(app.applicationContext)
        onNotifyTiles()
    }

    fun beginSource(sourceId: String, container: ObserverRuntimeContainer) {
        if (sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID) {
            audioOffNotices.clear()
            widgetStartOutcomes.clear()
        }
        ownerStopped.clear()
        container.controller.ensureObserving()
    }

    fun onStartObserving(container: ObserverAppContainer) {
        audioOffNotices.clear()
        widgetStartOutcomes.clear()
        ownerStopped.clear()
        container.controller.ensureObserving()
    }

    /** Called on main from `PhoneShellActivity.startWhenReady` (no disk I/O). */
    fun startWhenReadyOnResume(container: ObserverAppContainer) {
        if (ownerStopped.ownerStopped()) {
            container.controller.reconcile(ObserverStartMode.VisibleStart)
        } else {
            container.controller.ensureObserving()
        }
    }

    fun onSourceWish(
        sourceId: String,
        wish: SourceWish,
        container: ObserverAppContainer,
        saveWish: (String, SourceWish) -> SourceToggleResult,
        checkPermissionsGranted: (List<String>) -> Boolean,
        onAskPermission: (String, PriorSourceWish) -> Unit,
        onAfterBegin: () -> Unit,
    ) {
        PhoneDiagLog.appendRaw("kind=source id=$sourceId wish=${wish.name.lowercase()}")
        if (wish == SourceWish.On) {
            val prior = priorWishFor(container, sourceId)
            val result = saveWish(sourceId, SourceWish.On)
            val granted = checkPermissionsGranted(container.sources.requiredPermissions(sourceId))
            when (sourceOnStep(result, granted)) {
                SourceOnStep.NOT_SAVED -> Unit
                SourceOnStep.ASK -> onAskPermission(sourceId, prior)
                SourceOnStep.BEGIN -> {
                    beginSource(sourceId, container)
                    onAfterBegin()
                }
            }
        } else {
            if (sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID) {
                turnAudioOffFromApp()
            } else {
                saveWish(sourceId, SourceWish.Off)
                applyEffectiveCapture(ownerTurnedSourceOff = true)
            }
        }
    }

    fun endScreenFromOwner(container: ObserverAppContainer) {
        container.sources.setWish("screen", SourceWish.Off)
        ObserverForegroundService.screenSessionStopper?.invoke()
        ObserverForegroundService.refreshRunningCaptureTypes(app.applicationContext)
        applyEffectiveCapture(ownerTurnedSourceOff = true)
    }

    fun onScreenSessionEnded(container: ObserverRuntimeContainer) {
        screenEnded(
            sources = container.sources,
            controller = container.controller,
            later = { step -> mainHandler.post { step() } },
        ) {
            ObserverForegroundService.refreshRunningCaptureTypes(app.applicationContext)
        }
    }

    fun priorWishFor(container: ObserverAppContainer, sourceId: String): PriorSourceWish {
        val isExpressed = container.sources.isWishExpressed(sourceId)
        if (!isExpressed) return PriorSourceWish.Unexpressed
        val wish = container.sources.snapshot().sources.firstOrNull { it.sourceId == sourceId }?.wish
        return if (wish == SourceWish.On) PriorSourceWish.On else PriorSourceWish.Off
    }

    /**
     * Reconciles an awaiting runtime permission request (shared between
     * `PhoneShellActivity.onRequestPermissionsResult` and `handlePhoneResume`).
     *
     * Returns `true` if a newly granted source called [beginSource] (`ensureObserving`).
     */
    fun onCapturePermissionResult(
        container: ObserverRuntimeContainer,
        sourceId: String,
        priorWish: PriorSourceWish,
        allGranted: Boolean,
        saveWish: (String, SourceWish) -> SourceToggleResult = { id, wish -> container.sources.setWish(id, wish) },
    ): Boolean {
        var began = false
        if (allGranted) {
            val result = saveWish(sourceId, SourceWish.On)
            if (sourceOnStep(result, granted = true) == SourceOnStep.BEGIN) {
                beginSource(sourceId, container)
                if (ObserverForegroundService.heldCaptureForegroundTypes != null) {
                    ObserverForegroundService.refreshRunningCaptureTypes(app.applicationContext)
                }
                began = true
            }
        } else {
            when (denialWishWrite(priorWish)) {
                DenialWishWrite.RemoveEntry -> container.sources.clearExpressedWish(sourceId)
                DenialWishWrite.KeepOff -> saveWish(sourceId, SourceWish.Off)
                DenialWishWrite.KeepOn -> Unit
            }
        }
        permissionRequests.clearAwaiting()
        return began
    }

    /** Runs off-main from `ObserverAppContainer.onOwnerResumed()`. */
    fun handlePhoneResume(container: ObserverRuntimeContainer) {
        container.sources.tryReadStoreAgain()
        container.controller.refreshPermissions()
        for (sourceId in GRANTED_PERMISSION_CLEAR_SOURCE_IDS) {
            val permission = captureForegroundTypeForSourceId(sourceId)?.let(::capturePermission) ?: continue
            if (
                app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED &&
                permissionRequests.wasRequested(sourceId)
            ) {
                permissionRequests.clearRequested(sourceId)
            }
        }
        val awaiting = permissionRequests.readAwaiting()
        var grantCalledEnsureObserving = false
        if (awaiting != null) {
            container.sources.setPermissionRequestInFlight(null)
            if (awaiting.sourceId == CALENDAR_STREAM) {
                // Resume must not write calendar On or Off. The setup pane owns that wish.
                permissionRequests.clearAwaiting()
            } else {
                val required = container.sources.requiredPermissions(awaiting.sourceId)
                val granted = required.isNotEmpty() && required.all {
                    app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
                }
                grantCalledEnsureObserving = onCapturePermissionResult(
                    container = container,
                    sourceId = awaiting.sourceId,
                    priorWish = awaiting.priorWish,
                    allGranted = granted,
                )
            }
        }
        if (!grantCalledEnsureObserving) {
            applyEffectiveCapture(ownerTurnedSourceOff = false)
        }
    }

    private fun onStoreReadAgain(container: ObserverAppContainer) {
        FoldersRuntimes.current?.onSwitchesReadable()
        ScreenshotsRuntimes.current?.onSwitchesReadable()
        ObsidianRuntimes.current?.onSwitchesReadable()
        CalendarRuntimes.current?.onResume()
        notifyStoreRecoveryListeners()
        val hasRunnableWishedOn = container.sources.snapshot().sources.any { status ->
            status.wish == SourceWish.On &&
                status.sourceId !in SOURCES_WITHOUT_OBSERVER &&
                status.sourceId != "screen" &&
                container.sources.requiredPermissions(status.sourceId).all { perm ->
                    app.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
                }
        }
        if (!ownerStopped.ownerStopped() && hasRunnableWishedOn) {
            container.controller.ensureObserving()
        } else {
            applyEffectiveCapture(ownerTurnedSourceOff = false)
        }
        refreshWidgetAndUpdate()
    }

    /** Non-destructive owner retry from UI, executed off the Android main thread. */
    fun retryReadSwitches(container: ObserverAppContainer, onDone: (Boolean, WishStoreState) -> Unit) {
        container.runOffMain {
            val readable = runCatching { container.sources.tryReadStoreAgain() }.getOrDefault(false)
            if (!readable) {
                refreshWidgetAndUpdate()
            }
            val state = container.sources.unreadableState() ?: runCatching { wishStore.read() }.getOrDefault(WishStoreState.Absent)
            mainHandler.post { onDone(readable, state) }
        }
    }

    /** Explicit owner recovery action ("start with switches off"), executed off-main. */
    fun resetUnreadableSwitches(container: ObserverAppContainer, onDone: (WishSaveOutcome, WishStoreState) -> Unit) {
        container.runOffMain {
            val outcome = runCatching { container.sources.resetUnreadableStore() }
                .getOrElse { WishSaveOutcome.OriginalIntact(it.javaClass.simpleName) }
            if (outcome is WishSaveOutcome.Committed) {
                widgetStartOutcomes.clear()
                audioOffNotices.clear()
                // Turn off any active/paused watched folders inside FoldersSession's actor, and
                // reconcile Screenshots, Obsidian, and Calendar immediately so none remain stuck
                // in a stale unreadable/paused state.
                FoldersRuntimes.current?.turnOffAllForReset()
                ScreenshotsRuntimes.current?.onSwitchesReadable()
                ObsidianRuntimes.current?.onSwitchesReadable()
                CalendarRuntimes.current?.onResume()
                applyEffectiveCapture(ownerTurnedSourceOff = false)
                refreshWidgetAndUpdate()
                notifyStoreRecoveryListeners()
            }
            val state = container.sources.unreadableState() ?: runCatching { wishStore.read() }.getOrDefault(WishStoreState.Absent)
            mainHandler.post { onDone(outcome, state) }
        }
    }

    fun turnAudioOffFromWidget() {
        turnAudioOffFromExternal(TRIGGER_SOURCE_WIDGET)
    }

    fun turnAudioOffFromExternal(source: String) {
        val safeSource = when (source) {
            TRIGGER_SOURCE_SHORTCUT, TRIGGER_SOURCE_TILE, TRIGGER_SOURCE_WIDGET -> source
            else -> TRIGGER_SOURCE_WIDGET
        }
        PhoneDiagLog.appendRaw("kind=source id=$PHONE_WIDGET_AUDIO_SOURCE_ID wish=off from=$safeSource")
        performAudioOffInternal()
        refreshWidgetAndUpdate()
    }

    fun turnAudioOffFromApp() {
        performAudioOffInternal()
        refreshWidgetAndUpdate()
    }

    private fun performAudioOffInternal() {
        val container = app.runtime.containerIfInitialized
        val permissions = container?.controller?.permissionStatus ?: AndroidPermissionStatusReader(app).read()
        val declared = ObserverForegroundService.declaredCaptureForegroundTypes ?: emptySet()
        val serviceHeld = ObserverForegroundService.heldCaptureForegroundTypes != null
        val registrationIds = captureSourceIdentities().map { it.sourceId }
        val unreadableBeforeStop = isWishStoreUnreadable()

        val commitThroughRegistry: (() -> AudioOffCommit)? = if (container != null) {
            {
                val preWishes = container.sources.snapshot().sources.associate { it.sourceId to it.wish }
                if (container.sources.storeUnreadable) {
                    AudioOffCommit(
                        outcome = WishSaveOutcome.OriginalIntact(container.sources.unreadableState()?.detail),
                        wishesNow = preWishes,
                        storeUnreadable = true,
                    )
                } else {
                    when (val result = container.sources.setWish(PHONE_WIDGET_AUDIO_SOURCE_ID, SourceWish.Off)) {
                        is SourceToggleResult.NotSaved -> AudioOffCommit(
                            outcome = result.outcome,
                            wishesNow = preWishes,
                            storeUnreadable = container.sources.storeUnreadable,
                        )
                        else -> {
                            val postWishes = container.sources.snapshot().sources.associate { it.sourceId to it.wish }
                            AudioOffCommit(WishSaveOutcome.Committed, postWishes)
                        }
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
                val keepAttention = unreadableBeforeStop || isWishStoreUnreadable()
                if (serviceHeld) {
                    suppressInactiveReplacement = !keepAttention
                    inactiveNotificationRequested = keepAttention
                    ObserverForegroundService.stop(app)
                } else if (endSession) {
                    ObserverForegroundService.stop(app)
                }
                if (container != null) {
                    if (endSession) {
                        container.controller.stop()
                    } else {
                        container.sources.stopEnginesOutside(emptySet())
                    }
                }
            },
            recordOwnerStopped = { ownerStopped.recordStopped() },
            commitDesiredOff = { desiredStore.commitDesiredOff() },
            publishNotice = { reason ->
                audioOffNotices.recordNotice(reason)
                suppressInactiveReplacement = false
                inactiveNotificationRequested = true
            },
            clearNotice = { audioOffNotices.clear() },
        )
    }

    fun applyEffectiveCapture(
        ownerTurnedSourceOff: Boolean,
        suppressInactiveOnStop: Boolean = true,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                applyEffectiveCapture(ownerTurnedSourceOff, suppressInactiveOnStop)
            }
            return
        }
        if (ObserverForegroundService.screenConsentToken != null) return
        val container = app.runtime.containerIfInitialized ?: return
        val permissions = container.controller.permissionStatus
        val declared = ObserverForegroundService.declaredCaptureForegroundTypes ?: emptySet()
        val snapshot = container.sources.snapshot()
        val liveHeld = ObserverForegroundService.heldCaptureForegroundTypes
        val wishedTypes = if (snapshot.unreadableSwitches != null ||
            ownerStopped.ownerStopped() ||
            (liveHeld != null && !container.controller.desiredOn)
        ) {
            emptySet()
        } else {
            snapshot.sources
                .filter { it.wish == SourceWish.On }
                .mapNotNull { captureForegroundTypeForSourceId(it.sourceId) }
                .toSet()
        }
        val plan = effectiveCapturePlan(
            microphoneGranted = permissions.microphoneGranted,
            cameraGranted = permissions.cameraGranted,
            locationGranted = permissions.locationGranted,
            declared = declared,
            wishedOn = wishedTypes,
            liveHeld = liveHeld,
            mediaProjectionPromotable = ObserverForegroundService.isSessionPromotable(),
        )

        if (plan.endSession) {
            if (ownerTurnedSourceOff && snapshot.sources.none {
                    it.sourceId in SOURCES_WITHOUT_OBSERVER && it.wish == SourceWish.On
                }
            ) {
                ownerStopped.recordStopped()
            }
            desiredStore.commitDesiredOff()
            val suppress = suppressInactiveOnStop && snapshot.unreadableSwitches == null
            if (liveHeld != null && suppress) {
                suppressInactiveReplacement = true
            }
            if (suppress) {
                inactiveNotificationRequested = false
            }
            if (liveHeld != null || container.controller.desiredOn || ownerTurnedSourceOff) {
                container.controller.stop()
            }
        } else {
            if (liveHeld != null && liveHeld != plan.types) {
                ObserverForegroundService.refreshRunningCaptureTypes(app)
            }
            container.sources.stopEnginesOutside(plan.types)
        }
        CalendarRuntimes.current?.onResume()
    }

    fun stopObserverFromNotification() {
        // ⚠ Recorded BEFORE the stop, so a process death between the two cannot lose the owner's
        // decision and leave resume free to restart intake.
        val stopSaved = ownerStopped.recordStopped()
        CalendarRuntimes.current?.onOwnerStopped()
        ObsidianRuntimes.current?.onOwnerStopRequested(stopSaved)
        ScreenshotsRuntimes.current?.onOwnerStopRequested()
        FoldersRuntimes.current?.onOwnerStopRequested()
        ObserverForegroundService.clearScreenConsent()
        app.runtime.containerIfInitialized?.controller?.stop()
    }

    fun onAgeGateClosed() {
        desiredStore.commitDesiredOff()
    }

    @Synchronized
    fun refreshIntakeAndWidget(
        container: ObserverRuntimeContainer? = app.runtime.containerIfInitialized,
        readSources: () -> SourcesReadModel? = {
            val override = app.sourceReadOverride
            if (override != null) {
                override(container)
            } else {
                container?.sources?.snapshot() ?: run {
                    val coldRead = wishStore.read()
                    if (coldRead is WishStoreState.Unreadable) {
                        coldUnreadableReadModel(coldRead, paired = coldPaired(app.filesDir))
                    } else {
                        null
                    }
                }
            }
        },
    ) {
        val desiredOn = container?.controller?.desiredOn ?: false
        val fgsLive = ObserverForegroundService.heldCaptureForegroundTypes != null
        val notice = audioOffNotices.read()
        var effectiveStartOutcome = widgetStartOutcomes.read()
        var rawReadModel: SourcesReadModel? = null
        var presentedReadModel: SourcesReadModel? = null
        cachedIntakeModel = runCatching {
            val read = readSources()
            rawReadModel = read
            if (read?.sources?.any { it.sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID && it.state == SourceState.ON } == true) {
                widgetStartOutcomes.clear()
                effectiveStartOutcome = PhoneWidgetStartOutcome.None
            }
            val presented = presentAudioOffNotice(read, notice).also { presentedReadModel = it }
            derivePhoneIntakeNotification(
                snapshot = presented,
                fgsLive = fgsLive,
                desiredOn = desiredOn,
                notice = notice,
                startOutcome = effectiveStartOutcome,
            )
        }.getOrElse {
            PhoneIntakeNotificationModel(
                stateWord = STATUS_UNAVAILABLE,
                route = null,
            )
        }
        val hasEnabledSources = rawReadModel?.sources?.any { it.wish == SourceWish.On } == true
        val needsAttention = cachedIntakeModel.stateWord == phoneText("android.push.needs.attention")
        val stopped = !desiredOn && !needsAttention
        ObserverNotification.startAction = startCaptureAction(app.applicationContext, fgsLive, hasEnabledSources)
        // Publish the prepared result even when the source read failed. Neither a
        // second source read nor the journal status read may suppress this update.
        if (fgsLive) {
            ObserverForegroundService.refreshOngoingNotification(app.applicationContext, needsAttention)
        } else if (inactiveNotificationRequested) {
            ObserverForegroundService.refreshAttentionNotification(app.applicationContext, stopped = stopped)
        } else {
            ObserverForegroundService.refreshInactiveNotification(app.applicationContext, stopped = stopped)
        }

        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val unreadable = rawReadModel?.unreadableSwitches
        val statusRead = container?.let { initialized ->
            runCatching {
                val backlog = PhoneStatusSupplier.forContainer(initialized).invoke()
                val snapshot = buildIntakeStatusSnapshot(
                    backlog = backlog,
                    presentedReadModel = presentedReadModel,
                    rawReadModel = rawReadModel,
                    awaitingMarkConfirmation = phoneAwaitingMarkConfirmation(app.applicationContext),
                    recoveryCompleted = initialized.recoveryCompleted,
                    audioAwaitingCustody = phoneAudioAwaitingCustody(app.applicationContext, initialized),
                    gaps = phoneGapStatus(app.applicationContext, initialized, now, zone),
                )
                onStatusBacklogRead(
                    snapshot.takeIf { presentedReadModel != null },
                    snapshot.status,
                    rawReadModel,
                )
                snapshot.status
            }
        }
        val statusModel = applyWidgetPairing(
            statusRead?.getOrNull() ?: coldPhoneStatus(
                app.filesDir,
                app.cacheDir,
                now,
                zone,
                unreadable,
                garminInbox(app).aside().size,
                noBackupFilesDir = app.noBackupFilesDir,
            ),
        )
        cachedWidgetModel = renderPhoneObserverWidget(
            readModel = presentedReadModel,
            statusModel = statusModel,
            startOutcome = effectiveStartOutcome,
            notice = notice,
            keptCurrent = fgsLive,
            micHeld = audioMicHeld(),
        )
        onNotifyTiles()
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
        val model = cachedIntakeModel
        builder.setContentText(model.stateWord)
        val routeIntent = pendingIntentForNotification(context, model)
        if (routeIntent != null) {
            builder.setContentIntent(routeIntent)
        }
    }

    private fun pendingIntentForNotification(
        context: Context,
        model: PhoneIntakeNotificationModel,
    ): PendingIntent? {
        val route = model.route
        val launchIntent = when {
            model.openStatus -> Intent(context, PhoneShellActivity::class.java).apply {
                putExtra(PhoneShellActivity.EXTRA_OPEN_STATUS, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            route != null -> Intent(context, PhoneShellActivity::class.java).apply {
                putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(route))
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            else -> context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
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

    private fun unreadableIntakeNotificationModel(): PhoneIntakeNotificationModel =
        PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.needs.attention"),
            route = null,
            openStatus = true,
        )

    private fun coldUnreadableReadModel(
        unreadable: WishStoreState.Unreadable,
        paired: Boolean,
    ): SourcesReadModel = SourcesReadModel(
        observer = ObserverStatus(
            state = SourceState.NEEDS_ATTENTION,
            reason = ReasonCode.WISH_STORE_UNREADABLE,
            paired = paired,
        ),
        sources = listOf(
            SourceStatus(
                sourceId = PHONE_WIDGET_AUDIO_SOURCE_ID,
                wish = SourceWish.Off,
                state = SourceState.NEEDS_ATTENTION,
                reason = ReasonCode.WISH_STORE_UNREADABLE,
                wishExpressed = false,
            ),
        ),
        unreadableSwitches = unreadable,
    )

    private companion object {
        const val START_CAPTURE_REQUEST_CODE = 201
        const val STOP_CAPTURE_REQUEST_CODE = 202
        const val PHONE_ROUTE_REQUEST_CODE = 203
        val GRANTED_PERMISSION_CLEAR_SOURCE_IDS = listOf("audio", "camera", "location")
    }
}
