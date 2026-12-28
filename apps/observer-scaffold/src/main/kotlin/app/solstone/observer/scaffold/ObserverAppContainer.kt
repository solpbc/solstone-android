// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.solstone.core.observer.CapturePipeline
import app.solstone.core.observer.isProviderFresh
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.segment.Segmenter
import app.solstone.core.segment.systemZoneId
import app.solstone.core.spool.FileSpoolWriter
import app.solstone.core.spool.RecoveryPass
import app.solstone.core.spool.RecoveryScanner
import app.solstone.core.spool.applyRecoveryActions
import app.solstone.core.spool.emitDroppedRecoveryEvents
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.identity.confirmedFor
import app.solstone.platform.identity.file.CommitMarkerStatus
import app.solstone.platform.identity.file.PairingCommitMarker
import app.solstone.observer.harness.AsyncLoad
import app.solstone.observer.harness.BacklogStatusReader
import app.solstone.observer.harness.HarnessController
import app.solstone.observer.harness.HarnessDiagnostics
import app.solstone.observer.harness.JournalCacheCoordinator
import app.solstone.observer.harness.ObserverLifecycle
import app.solstone.observer.harness.ObserverStartMode
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.RealBacklogStatusReader
import app.solstone.observer.harness.SourceRegistry
import app.solstone.observer.harness.SourceRuntimeSnapshot
import app.solstone.observer.harness.SourceToggleResult
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.screenEnded
import app.solstone.observer.harness.sourceRuntimeSnapshotFromEngines
import app.solstone.observer.harness.VisibleCaptureOwnerRegistry
import app.solstone.platform.camera.still.SingleHolderCameraLock
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.captureForegroundTypesFromTokens
import app.solstone.platform.fgs.effectiveCapturePlan
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.RoomSealedSegmentSink
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.SpoolRoomReconciler
import app.solstone.platform.persistence.room.occupiedDirSegments
import app.solstone.platform.persistence.room.openSolstonePersistenceDatabase
import app.solstone.observer.harness.CaptureRestartSequencer
import app.solstone.observer.harness.ServiceDestroyWaitSeam
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore
import app.solstone.observer.harness.syncingOnSeal
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

interface ObserverRuntimeContainer {
    val controller: HarnessController
    val cameraLock: SingleHolderCameraLock
    val captureAuthority: VisibleCaptureOwnerRegistry
    val asyncLoad: AsyncLoad
    val flavor: SharedObserverFlavor
    val sources: SourceRegistry
    val backlogStatus: BacklogStatusReader
    val recoveryCompleted: Boolean
    val inFlightAudioIds: Set<String> get() = emptySet()
    fun setBackgroundStatusRefreshListener(listener: (() -> Unit)?)
    fun rehydrateInBackground()
    fun close()
}

/**
 * The journal the gap notices are measured against. Stamping a different one marks every notice seen,
 * so only a pairing the owner answered for counts: a replacement they may yet refuse changes nothing.
 */
internal fun journalIdToStamp(marker: PairingCommitMarker?, isConfirmed: (String) -> Boolean): String? =
    marker?.takeIf { it.status == CommitMarkerStatus.COMMITTED && isConfirmed(it.clientCertSha256.orEmpty()) }?.instanceId

/** Isolates routine spool-to-Room reconciliation failures so confirmed-copy eviction still runs. */
internal fun runJournalCacheMaintenancePass(
    reconcile: () -> Unit,
    finish: () -> Unit,
    onReconcileError: (Throwable) -> Unit,
) {
    runCatching(reconcile).onFailure(onReconcileError)
    finish()
}

/**
 * Attaches both synchronous legacy confirmation listening and active-pairing observation (covering
 * keyed pairings), returning a single cleanup handle invoked on container close.
 */
internal fun attachPairingGapListeners(
    confirmation: app.solstone.core.identity.JournalConfirmationStore?,
    observePairingChanges: ((() -> Unit) -> SubscriptionHandle)?,
    onChanged: () -> Unit,
): () -> Unit {
    val removeConfirm = confirmation?.addListener(onChanged)
    val pairingSub = observePairingChanges?.invoke(onChanged)
    return {
        pairingSub?.cancel()
        removeConfirm?.invoke()
    }
}

class ObserverAppContainer(
    private val context: Context,
    private val spec: FormFactorSpec,
    private val syncFailureReporter: (String, Throwable) -> Unit = { _, _ -> },
    private val gapListener: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    private val database: SolstonePersistenceDatabase = openSolstonePersistenceDatabase(context),
    private val ownsDatabase: Boolean = true,
) : ObserverRuntimeContainer {
    override val cameraLock = SingleHolderCameraLock()
    override val captureAuthority = VisibleCaptureOwnerRegistry()
    @Volatile var calendarNeedsAttention: () -> Boolean = { false }
    @Volatile var obsidianNeedsAttention: () -> Boolean = { false }
    @Volatile var obsidianHasAccess: () -> Boolean = { false }
    @Volatile var obsidianPaused: () -> Boolean = { false }
    @Volatile var obsidianCapability: () -> Boolean? = { null }
    @Volatile var screenshotsHasAccess: () -> Boolean = { false }
    @Volatile var screenshotsPaused: () -> Boolean = { false }
    @Volatile var screenshotsCapability: () -> Boolean? = { null }
    @Volatile var foldersNeedsAttention: () -> Boolean = { false }
    @Volatile var foldersHasAccess: () -> Boolean = { true }
    @Volatile var foldersPaused: () -> Boolean = { false }
    @Volatile var foldersPending: () -> Int = { 0 }
    internal val captureSetup = createCaptureSetup(
        context,
        cameraLock,
        spec.registerScreenSource,
        spec.registerCalendarSource,
        { calendarNeedsAttention() },
        registerObsidianSource = spec.registerObsidianSource,
        obsidianNeedsAttention = { obsidianNeedsAttention() },
        obsidianHasAccess = { obsidianHasAccess() },
        obsidianPaused = { obsidianPaused() },
        registerScreenshotsSource = spec.registerScreenshotsSource,
        screenshotsHasAccess = { screenshotsHasAccess() },
        screenshotsPaused = { screenshotsPaused() },
        registerFoldersSource = spec.registerFoldersSource,
        foldersNeedsAttention = { foldersNeedsAttention() },
        foldersHasAccess = { foldersHasAccess() },
        foldersPaused = { foldersPaused() },
        gapListener = gapListener,
    )
    private val spoolDir = context.filesDir.toPath().resolve("spool")
    fun dismissScreenFailure() {
        captureSetup.dismissScreenFailure()
        sources.refreshSubscribers()
    }

    fun persistenceDatabase(): SolstonePersistenceDatabase = database
    fun spoolDirectory(): java.nio.file.Path = spoolDir
    private val finisher = ConfirmedCopyFinisher(
        spoolRoot = spoolDir,
        dao = database.segmentDao(),
        log = { message -> Log.w(FINISHER_LOG_TAG, message) },
    )
    private val background = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    override val asyncLoad = AsyncLoad(
        background = { task -> background.execute { task() } },
        main = { task -> mainHandler.post { task() } },
    )
    private val journalCacheCoordinator = JournalCacheCoordinator(
        canRun = { recoveryCompleted },
        submit = { task ->
            try {
                background.execute(task)
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        },
        monotonicElapsedMs = SystemClock::elapsedRealtime,
        runPass = {
            runJournalCacheMaintenancePass(
                reconcile = {
                    SpoolRoomReconciler(spoolDir, database.segmentDao()) { line ->
                        Log.w("SpoolRoomReconciler", line)
                    }.reconcile()
                },
                finish = { finisher.finishPass() },
                onReconcileError = { error ->
                    Log.w("SpoolRoomReconciler", "routine reconcile failed: ${error.javaClass.simpleName}", error)
                },
            )
        },
    )

    @Volatile private var activePipeline: CapturePipeline? = null
    @Volatile private var backgroundStatusRefreshListener: (() -> Unit)? = null

    /**
     * Set by an app that has a stop control, so its sources read `paused` rather than
     * `setting up` after the owner stops intake. ⛔ Never a proxy for "the observer is off": the
     * window between launch and the pipeline coming up is genuinely `setting up`.
     */
    @Volatile var ownerStoppedProvider: () -> Boolean = { false }
    @Volatile var phoneResumeHandler: (() -> Unit)? = null
    private val destroyLock = Object()
    private val destroyWaitSeam = ServiceDestroyWaitSeam { timeoutMs ->
        synchronized(destroyLock) {
            if (ObserverForegroundService.heldCaptureForegroundTypes == null) return@ServiceDestroyWaitSeam true
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (ObserverForegroundService.heldCaptureForegroundTypes == null) return@ServiceDestroyWaitSeam true
                val waitMs = deadline - System.currentTimeMillis()
                if (waitMs <= 0) break
                destroyLock.wait(waitMs.coerceAtMost(100L))
            }
            ObserverForegroundService.heldCaptureForegroundTypes == null
        }
    }
    private val lifecycle = IdempotentPipelineLifecycle(
        startForeground = {
            ObserverForegroundService.startFromVisibleContext(context)
            wakeStatusPoll()
        },
        stopForeground = { ObserverForegroundService.stop(context) },
        buildPipeline = ::newPipeline,
        startPipeline = { it.start() },
        stopPipeline = { it.stop() },
        isRunning = { sourceSnapshot().engineRunning },
        onActiveChanged = {
            activePipeline = it
            if (it != null) wakeStatusPoll()
        },
        canStart = { recoveryCompleted },
        onStartDeferred = { deferredStart.defer(ObserverStartMode.VisibleStart) },
        onAlreadyForegroundStartDeferred = { deferredStart.defer(ObserverStartMode.ForegroundServiceStart) },
        onStartCancelled = { deferredStart.cancel() },
        destroySeam = destroyWaitSeam,
        isDesiredOn = { controller.desiredOn },
        isVisibleOwnerPresent = { captureAuthority.isVisibleOwnerPresent() },
        asyncExecutor = { task -> background.execute(task) },
        onRestartFinished = { backgroundStatusRefreshListener?.invoke() },
        screenSessionLive = { ObserverForegroundService.isScreenSessionLive() },
        refreshWithoutStoppingService = { ObserverForegroundService.refreshRunningCaptureTypes(context) },
    )

    private var removePairingListeners: (() -> Unit)? = null
    private var removeTransferActivityListener: AutoCloseable? = null

    override val flavor: SharedObserverFlavor = buildObserverFlavor(
        context = context,
        spec = spec,
        cameraLock = cameraLock,
        lifecycle = lifecycle,
        sourceSnapshot = ::sourceSnapshot,
        database = database,
        spoolDir = spoolDir,
        visibleCaptureAuthority = captureAuthority,
        obsidianCapability = { obsidianCapability() },
        screenshotsCapability = { screenshotsCapability() },
        pendingFolders = { foldersPending() },
    )

    override val controller: HarnessController = flavor.controller
    override val backlogStatus: BacklogStatusReader =
        flavor.backlogStatus ?: RealBacklogStatusReader(
            dao = database.segmentDao(),
            plStatus = controller::currentPlStatus,
            calendarCapability = { instanceId, caFingerprint ->
                database.calendarDao().capability(instanceId, caFingerprint)?.calendarNotes
            },
            obsidianCapability = { obsidianCapability() },
            screenshotsCapability = { screenshotsCapability() },
            pendingFolders = { foldersPending() },
            activelyTransferring = { app.solstone.platform.work.SyncTransferActivity.tracker.isActivelyTransferring() },
            present = controller::presentConnection,
        )
    override val sources = SourceRegistry(
        controller = controller,
        registrations = captureSetup.registrations,
        main = { task -> mainHandler.post { task() } },
        wishStore = FileSourceWishStore(context.filesDir.resolve("source-wishes")),
        // ⚠ Read through the property so the app can install it after construction — the container
        // is shared with surfaces that have no stop control, and the phone's own store is the only
        // thing that knows the difference between *never asked* and *asked to stop*.
        ownerStopped = { ownerStoppedProvider() },
        permissionAskedElsewhere = { sourceId -> spec.permissionAskedElsewhere(context, sourceId) },
    )
    @Volatile override var recoveryCompleted: Boolean = false
        private set
    @Volatile private var recoveryClosed = false
    override val inFlightAudioIds: Set<String>
        get() = captureSetup.inFlightAudioIds()
    val inFlightScreenIds: Set<String>
        get() = captureSetup.inFlightScreenIds()
    @Volatile var onScreenOwnerStart: (() -> Unit)? = null
    @Volatile var onScreenEndedHook: (() -> Unit)? = null
    /** False when the host app owns Notification 101 refreshes (e.g. phone intake controller). */
    @Volatile var managesServiceNotification: Boolean = true
    private val deferredStart: DeferredStart = DeferredStart(
        ready = { recoveryCompleted },
        later = { task -> background.execute(task) },
        start = { mode ->
            // Already in the foreground and allowed, this does what it would have done at once. Reconciling
            // instead would start nothing at all while any one source lacks its foreground type.
            if (mode != ObserverStartMode.ForegroundServiceStart) controller.reconcile(mode)
            else lifecycle.startWhenAlreadyForeground()
        },
    )

    /**
     * Journal checks run here, never on [background]: a check can take seconds (a saved address
     * timing out before the relay answers), and every status read waits on [background].
     */
    private val checks = Executors.newSingleThreadExecutor()
    private val checkQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun requestCheck() {
        if (recoveryClosed) return
        if (!checkQueued.compareAndSet(false, true)) return
        try {
            checks.execute {
                checkQueued.set(false)
                if (recoveryClosed) return@execute
                val checked = runCatching { controller.checkIfDue() }.getOrDefault(false)
                if (checked) {
                    refreshStatusInBackground()
                    reschedulePollIfBackgroundIdle()
                }
            }
        } catch (_: RejectedExecutionException) {
            checkQueued.set(false)
        }
    }

    private fun refreshStatusInBackground() {
        if (recoveryClosed) return
        try {
            background.execute {
                runCatching { backgroundStatusRefreshListener?.invoke() }
                scheduleConnectionChange()
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private val connectionChangeRunnable = Runnable { refreshStatusInBackground() }

    /** The presented connection or active-transfer window can change between ticks (grace, dwell, linger, 15s decay); redraw then. */
    private fun scheduleConnectionChange() {
        if (recoveryClosed) return
        val connectionInMs = runCatching { controller.connectionChangeInMs() }.getOrNull()
        val tracker = app.solstone.platform.work.SyncTransferActivity.tracker
        val nowMs = tracker.nowMs()
        val transferDecayInMs = tracker.nextDecayAtMs(nowMs)?.let { (it - nowMs).coerceAtLeast(0L) }
        val delayMs = computeNextStatusWakeDelayMs(
            connectionChangeInMs = connectionInMs,
            transferDecayInMs = transferDecayInMs,
            pollIntervalMs = currentPollIntervalMs(),
        ) ?: return
        mainHandler.removeCallbacks(connectionChangeRunnable)
        mainHandler.postDelayed(connectionChangeRunnable, delayMs)
    }

    private val foregroundLock = Any()
    private val activeForegroundOwners = mutableSetOf<String>()
    @Volatile private var ownerInForeground = false

    /**
     * The app's window came to the foreground or left it. In the foreground the journal is checked
     * more often, and coming forward checks at once when one is due.
     */
    fun onOwnerForeground(inForeground: Boolean, ownerKey: String = DEFAULT_FOREGROUND_OWNER) {
        val (becameForeground, nowInForeground) = synchronized(foregroundLock) {
            val was = activeForegroundOwners.isNotEmpty()
            if (inForeground) activeForegroundOwners.add(ownerKey) else activeForegroundOwners.remove(ownerKey)
            val now = activeForegroundOwners.isNotEmpty()
            ownerInForeground = now
            Pair(!was && now, now)
        }
        controller.onForeground(nowInForeground)
        if (!nowInForeground) return
        if (becameForeground) {
            wakeStatusPoll()
        } else {
            requestCheck()
            scheduleConnectionChange()
        }
    }

    private fun isBackgroundIdle(): Boolean =
        !ownerInForeground &&
            ObserverForegroundService.heldCaptureForegroundTypes == null &&
            !controller.desiredOn

    private fun currentPollIntervalMs(): Long = statusPollIntervalMs(
        inForeground = ownerInForeground,
        fgsLive = ObserverForegroundService.heldCaptureForegroundTypes != null,
        desiredOn = controller.desiredOn,
        nextBackgroundCheckInMs = if (isBackgroundIdle()) {
            runCatching { controller.nextBackgroundCheckInMs() }.getOrNull()
        } else {
            null
        },
    )

    private fun wakeStatusPoll() {
        if (recoveryClosed) return
        mainHandler.post {
            if (recoveryClosed) return@post
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.post(pollRunnable)
        }
    }

    private fun reschedulePollIfBackgroundIdle() {
        if (recoveryClosed || !isBackgroundIdle()) return
        mainHandler.post {
            if (recoveryClosed || !isBackgroundIdle()) return@post
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.postDelayed(pollRunnable, currentPollIntervalMs())
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (recoveryClosed) return
            journalCacheCoordinator.requestRoutinePass()
            requestCheck()
            try {
                background.execute {
                    if (recoveryClosed) return@execute
                    runCatching { controller.reconcile(ObserverStartMode.Rehydrate) }
                    runCatching {
                        val current = controller.diagnostics()
                        backgroundStatusRefreshListener?.invoke()
                        sources.refreshSubscribersIfChanged()
                        if (managesServiceNotification) refreshServiceNotification(current)
                    }
                    scheduleConnectionChange()
                }
            } catch (_: RejectedExecutionException) {
                return
            }
            if (!recoveryClosed) {
                mainHandler.postDelayed(this, currentPollIntervalMs())
            }
        }
    }

    init {
        flavor.opportunisticSync?.diagnosticReporter = syncFailureReporter
        controller.restartStoppedEngines = { sources.restartStoppedEngines() }
        if (spec.matchForegroundTypesToWishes) {
            controller.mediaProjectionPromotable = { ObserverForegroundService.isSessionPromotable() }
            controller.blockStartWhenEffectiveEmpty = {
                val permissions = controller.permissionStatus
                val declared = captureForegroundTypesFromTokens(spec.declaredCaptureForegroundTypes)
                val regMap = captureSetup.registrations.associateBy { it.sourceId }
                val wishes = sources.snapshot().sources
                    .filter { it.wish == SourceWish.On }
                    .mapNotNull { regMap[it.sourceId]?.captureForegroundType }
                    .toSet()
                val plan = effectiveCapturePlan(
                    microphoneGranted = permissions.microphoneGranted,
                    cameraGranted = permissions.cameraGranted,
                    locationGranted = permissions.locationGranted,
                    declared = declared,
                    wishedOn = wishes,
                    liveHeld = ObserverForegroundService.heldCaptureForegroundTypes,
                    mediaProjectionPromotable = ObserverForegroundService.isSessionPromotable(),
                )
                plan.endSession
            }
        }
        if (spec.registerScreenSource) {
            ObserverForegroundService.onScreenSessionStarted = {
                val outcome = sources.setWish("screen", SourceWish.On)
                if (outcome is app.solstone.observer.harness.SourceToggleResult.NotSaved) {
                    ObserverForegroundService.screenSessionStopper?.invoke()
                } else {
                    onScreenOwnerStart?.invoke()
                    controller.ensureObserving()
                }
            }
            fun endScreen() {
                val hook = onScreenEndedHook
                if (hook != null) {
                    hook()
                } else {
                    screenEnded(sources, controller, later = { step -> mainHandler.post { step() } }) {
                        ObserverForegroundService.refreshRunningCaptureTypes(context)
                    }
                }
            }
            ObserverForegroundService.onScreenSessionEnded = { endScreen() }
            ObserverForegroundService.onScreenStorageBlocked = {
                captureSetup.recordScreenStorageBlocked()
                endScreen()
                sources.refreshSubscribers()
            }
        }
        ObserverForegroundService.onDestroyCallback = {
            synchronized(destroyLock) {
                destroyLock.notifyAll()
            }
        }
        controller.onPairingCommitted = { applyPairedJournal() }
        // Keep synchronous legacy confirmation listener attached alongside async-warmed keyed
        // observation so a legacy confirmation immediately stamps GapNoticeStore.
        removePairingListeners = attachPairingGapListeners(
            confirmation = flavor.journalConfirmation,
            observePairingChanges = flavor.observePairingChanges,
            onChanged = { applyPairedJournal() },
        )
        removeTransferActivityListener = app.solstone.platform.work.SyncTransferActivity.tracker.addOnChangeListener {
            refreshStatusInBackground()
        }
        controller.schedulePeriodicSync()
        mainHandler.post(pollRunnable)
        background.execute {
            val gaps = captureSetup.gaps
            val filesDir = context.filesDir.toPath()
            val unknown = mutableListOf<String>()
            val pass = RecoveryPass { recoveryClosed }
            pass.run(
                steps = listOf(
                    {
                        gaps?.conversion(
                            listOf(
                                "audio" to filesDir.resolve("audio-interruption"),
                                "other" to filesDir.resolve("other-interruption"),
                                "unknown" to filesDir.resolve("unknown-interruption"),
                                "screen" to filesDir.resolve("screen-interruption"),
                            ),
                        )
                    },
                    { gaps?.journalId(committedJournalId()) },
                    {
                        SpoolRoomReconciler(spoolDir, database.segmentDao()) { line ->
                            Log.w("SpoolRoomReconciler", line)
                        }.reconcile()
                    },
                    { captureSetup.recoverAudio(spoolDir, database.segmentDao(), captureSetup.inFlightAudioIds()) },
                    { captureSetup.recoverScreen(spoolDir, database.segmentDao(), captureSetup.inFlightScreenIds()) },
                    {
                        val events = applyRecoveryActions(
                            RecoveryScanner(spoolDir).scan(System.currentTimeMillis()),
                            gaps,
                            unknown,
                            filesDir,
                        )
                        emitDroppedRecoveryEvents(events, gapListener)
                    },
                    {
                        SpoolRoomReconciler(
                            baseDir = spoolDir,
                            dao = database.segmentDao(),
                            log = { line -> Log.w("SpoolRoomReconciler", line) },
                            pruneUnmatchedWatchIntents = true,
                        ).reconcile()
                    },
                    { gaps?.dropGoneSeenMaterials() },
                    { gaps?.sweepMilestone(unknown.toList()) },
                ),
            )
            if (!pass.passEnded) return@execute
            recoveryCompleted = true
            journalCacheCoordinator.requestImmediatePass()
            ObserverHarnessRuntime.hooks?.onRecoveryComplete?.invoke()
            deferredStart.run()
        }
    }

    /** A pairing that commits now, not at the next process start. */
    fun applyPairedJournal() {
        wakeStatusPoll()
        try {
            background.execute {
                if (recoveryClosed) return@execute
                captureSetup.gaps?.journalId(committedJournalId())
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun committedJournalId(): String? =
        flavor.committedJournalId?.invoke()
            ?: journalIdToStamp(PairingCommitMarker.parse(java.io.File(context.filesDir, "pl/pairing.commit"))) { fingerprint ->
                flavor.journalConfirmation?.let { confirmedFor(JournalConfirmationPolicy.consults, it, fingerprint) } ?: true
            }

    override fun close() {
        recoveryClosed = true
        removePairingListeners?.invoke()
        removePairingListeners = null
        removeTransferActivityListener?.close()
        removeTransferActivityListener = null
        ObserverForegroundService.onDestroyCallback = null
        journalCacheCoordinator.close()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(connectionChangeRunnable)
        checks.shutdownNow()
        runCatching { controller.stop() }
        background.shutdown()
        runCatching { background.awaitTermination(2, TimeUnit.SECONDS) }
        if (ownsDatabase) database.close()
    }

    /**
     * The owner has come back to the app.
     *
     * 🔴 **Off the main thread, and that is not an optimisation.** Doing it inline in `onResume`
     * meant every activity launch could express wishes, **write the wish-store file** and **start
     * capture engines** synchronously on the main thread — real jank at every launch, and it
     * destabilised the instrumented phone-shell suite so badly that three consecutive runs failed
     * in three *different* places. A different failure set each run is contention, not a broken
     * assertion.
     *
     * ⚠ Reconcile capture permissions for an owner who
     * allowed a capture permission in system Settings: no in-app callback fires for that, so
     * returning here is the only place it can be observed.
     */
    fun onOwnerResumed() {
        background.execute {
            val phoneHandler = phoneResumeHandler
            if (phoneHandler != null) {
                phoneHandler.invoke()
            } else {
                val before = sources.snapshot().sources.count { it.wishExpressed }
                runCatching { sources.onPermissionStatus(controller.refreshPermissions()) }
                // ⚠ A Settings grant that newly expresses a source is the owner asking for intake, so it
                // owes the same `ensureObserving` that the in-app toggle does. ⛔ Only when something
                // was newly expressed — a plain resume must not re-assert an intent the owner revoked
                // with `stop intake`.
                val after = sources.snapshot().sources.count { it.wishExpressed }
                // ⚠ A Settings grant that newly expressed a source is the owner asking, so it brings
                // intake up even if they had stopped it — asking again is asking.
                if (after > before) runCatching { controller.ensureObserving() }
            }
        }
    }

    /**
     * The pairing scanner is about to ask for the camera, or to send the owner to system Settings
     * for it.
     *
     * 🔴 **Call this BEFORE the ask, not after the answer.** [onOwnerResumed] reads a granted
     * capture permission with no stored wish as the owner asking for that source, and the very next
     * resume after the grant is the one that would see it. Allowing the camera to scan one pairing
     * code is not asking for timed photos, so every camera source the owner has not chosen either
     * way is recorded `Off` first; the owner can still turn it on from its own control.
     *
     * ✅ Ordered by the executor rather than by luck: it is single-threaded and FIFO, this is queued
     * before the request is issued, and any resume that can observe the grant is queued after it.
     */
    fun onScannerNeedsCamera() {
        val cameraSourceIds = captureSetup.registrations
            .filter { it.captureForegroundType == CaptureForegroundType.CAMERA }
            .map { it.sourceId }
        background.execute {
            cameraSourceIds.forEach { id -> runCatching { sources.expressOffIfUnexpressed(id) } }
        }
    }

    /**
     * Block until everything already queued on the background thread has run.
     *
     * ⚠ **A barrier, not a sleep.** The executor is single-threaded and FIFO, so a task submitted
     * now completes only after every task submitted before it — which is exactly the ordering
     * guarantee an assertion about "has the effect landed yet" needs.
     *
     * 🔴 **This exists because the instrumented phone-shell suite shares one process-wide container
     * and this one thread, so a test's assertions race work queued by whatever ran before it.**
     * Five device-gate runs over the same afternoon failed in five *different* places and one was
     * fully green; each failing test passed in isolation. That is contention, and re-running until
     * green is how a flaky gate stops meaning anything. ⛔ Do not replace a call to this with a
     * longer timeout: the timeout hides the queue instead of draining it.
     */
    fun awaitBackgroundIdle(timeoutMs: Long = 10_000L): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        return try {
            background.execute { done.countDown() }
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            true
        }
    }

    override fun rehydrateInBackground() {
        background.execute {
            runCatching { controller.reconcile(ObserverStartMode.Rehydrate) }
        }
    }

    override fun setBackgroundStatusRefreshListener(listener: (() -> Unit)?) {
        backgroundStatusRefreshListener = listener
    }

    fun activateSourceWhenAlreadyForeground(
        sourceId: String,
        onWishCommitted: () -> Unit = {},
    ): ForegroundSourceActivation {
        require(sources.snapshot().sources.any { it.sourceId == sourceId }) { "unknown source $sourceId" }
        val readiness = controller.startReadiness(ObserverStartMode.ForegroundServiceStart)
        if (!readiness.allowed) {
            controller.recordStartRefusal()
            return ForegroundSourceActivation.StartRefused(readiness.blockers.first())
        }
        val wishResult = sources.setWish(sourceId, SourceWish.On, onCommitted = onWishCommitted)
        if (wishResult is SourceToggleResult.NotSaved) {
            return ForegroundSourceActivation.Actuated(wishResult)
        }
        val started = controller.startWhenAlreadyForeground()
        if (!started.allowed) {
            return ForegroundSourceActivation.StartRefused(started.blockers.first())
        }
        val effectiveResult = if (wishResult == SourceToggleResult.AwaitingObserver && activePipeline != null) {
            SourceToggleResult.Applied
        } else {
            wishResult
        }
        return ForegroundSourceActivation.Actuated(effectiveResult)
    }

    /** Executes work on this container's off-main background executor. */
    fun runOffMain(task: () -> Unit) {
        background.execute(task)
    }

    private fun newPipeline(): CapturePipeline =
        CapturePipeline(
            segmenter = Segmenter(::systemZoneId),
            spoolWriter = FileSpoolWriter(
                baseDir = spoolDir,
                occupiedLeaves = { day, stream -> database.segmentDao().occupiedDirSegments(day, stream) },
                gaps = captureSetup.gaps,
            ),
            sealedSink = syncingOnSeal(RoomSealedSegmentSink(database.segmentDao())) { controller.syncNow() },
            payloadBytes = captureSetup.payloadBytesProvider,
            engines = sources.engines,
            nowProvider = System::currentTimeMillis,
            tickIntervalMs = TICK_INTERVAL_MS,
        )

    fun refreshServiceNotification(current: HarnessDiagnostics = controller.diagnostics()) {
        if (!controller.desiredOn || ObserverForegroundService.heldCaptureForegroundTypes == null) return
        val snapshot = sources.snapshot()
        val needsAttention = snapshot.sources.any { it.wish == SourceWish.On && it.state == SourceState.NEEDS_ATTENTION } || current.state == SourceState.NEEDS_ATTENTION
        // The service posts only when what the notification shows changes.
        ObserverForegroundService.refreshOngoingNotification(context, needsAttention)
    }

    private fun sourceSnapshot(): SourceRuntimeSnapshot {
        val pipeline = activePipeline
        // Global reducer inputs: observer wish, all-required permissions, FGS freshness, and pairing
        // come from HarnessController; start-issued comes from the active pipeline; running and silenced
        // aggregate conditions; provider freshness is pipeline-wide; storage uses CaptureSetup's shared seam.
        // Per-source wish, declared permissions, condition running/silenced/paused/attention are assembled
        // in SourceRegistry.
        return sourceRuntimeSnapshotFromEngines(
            engines = sources.engines,
            providerEmitting = isProviderFresh(
                startedEpochMs = pipeline?.startedEpochMs(),
                lastEmissionEpochMs = pipeline?.lastEmissionEpochMs(),
                nowEpochMs = System.currentTimeMillis(),
            ),
            storageOk = captureSetup.storageOk(),
            engineStartIssued = pipeline != null,
        )
    }

    internal companion object {
        const val TICK_INTERVAL_MS = 5_000L
        const val STATUS_POLL_INTERVAL_MS = 5_000L
        const val BACKGROUND_IDLE_POLL_INTERVAL_MS = 60_000L
        private const val BACKGROUND_PROBE_MARGIN_MS = 50L
        private const val DEFAULT_FOREGROUND_OWNER = "default"
        const val FINISHER_LOG_TAG = "ConfirmedCopyFinisher"

        /**
         * Returns the next status-poll interval in ms. Active foreground, live capture service,
         * or desired-on capture poll at [STATUS_POLL_INTERVAL_MS]; idle background aligns to the
         * next due background journal check (with a small margin so probes never phase-slip past
         * the background connection lease) or [BACKGROUND_IDLE_POLL_INTERVAL_MS] when idle/unpaired.
         */
        fun statusPollIntervalMs(
            inForeground: Boolean,
            fgsLive: Boolean,
            desiredOn: Boolean,
            nextBackgroundCheckInMs: Long? = null,
        ): Long {
            if (inForeground || fgsLive || desiredOn) return STATUS_POLL_INTERVAL_MS
            val nextCheck = nextBackgroundCheckInMs ?: return BACKGROUND_IDLE_POLL_INTERVAL_MS
            return (nextCheck.coerceAtLeast(0L) + BACKGROUND_PROBE_MARGIN_MS)
                .coerceIn(STATUS_POLL_INTERVAL_MS, BACKGROUND_IDLE_POLL_INTERVAL_MS + BACKGROUND_PROBE_MARGIN_MS)
        }

        /**
         * Returns the next timer delay in ms for redrawing status between periodic polls.
         * Short connection transitions (grace, dwell, 1.5s linger) below [pollIntervalMs]
         * and active-transfer decay deadlines (up to 15s, even when >= [pollIntervalMs])
         * both schedule an exact wakeup.
         */
        fun computeNextStatusWakeDelayMs(
            connectionChangeInMs: Long?,
            transferDecayInMs: Long?,
            pollIntervalMs: Long = STATUS_POLL_INTERVAL_MS,
        ): Long? {
            val connDelay = connectionChangeInMs?.takeIf { it < pollIntervalMs }
            val transferDelay = transferDecayInMs?.coerceAtLeast(0L)
            return listOfNotNull(connDelay, transferDelay).minOrNull()?.let { it.coerceAtLeast(0L) + 1L }
        }
    }
}

sealed interface ForegroundSourceActivation {
    data class StartRefused(val reason: ReasonCode) : ForegroundSourceActivation
    data class Actuated(val result: SourceToggleResult) : ForegroundSourceActivation
}

/**
 * A start asked for before recovery finished, kept for when it has. ⚠ Recovery runs on another thread and can finish
 * between the lifecycle finding it unfinished and the start being kept here. [run] has then been and gone, so
 * [defer] looks again. Otherwise the service runs, the owner's start reads as taken, and nothing is taken in.
 */
internal class DeferredStart(
    private val ready: () -> Boolean,
    private val later: (Runnable) -> Unit,
    private val start: (ObserverStartMode) -> Unit,
) {
    private val waiting = java.util.concurrent.atomic.AtomicReference<ObserverStartMode?>()

    fun defer(mode: ObserverStartMode) {
        waiting.set(mode)
        if (!ready()) return
        try {
            later(Runnable { run() })
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    fun run() {
        waiting.getAndSet(null)?.let(start)
    }

    fun cancel() = waiting.set(null)
}

internal class IdempotentPipelineLifecycle<T>(
    private val startForeground: () -> Unit,
    private val stopForeground: () -> Unit,
    private val buildPipeline: () -> T,
    private val startPipeline: (T) -> Unit,
    private val stopPipeline: (T) -> Unit,
    private val isRunning: (T) -> Boolean,
    private val onActiveChanged: (T?) -> Unit,
    private val canStart: () -> Boolean,
    private val onStartDeferred: () -> Unit,
    private val onAlreadyForegroundStartDeferred: () -> Unit = onStartDeferred,
    private val onStartCancelled: () -> Unit,
    destroySeam: ServiceDestroyWaitSeam = ServiceDestroyWaitSeam { true },
    private val isDesiredOn: () -> Boolean = { true },
    isVisibleOwnerPresent: () -> Boolean = { false },
    private val asyncExecutor: (Runnable) -> Unit = { it.run() },
    private val onRestartFinished: () -> Unit = {},
    screenSessionLive: () -> Boolean = { false },
    refreshWithoutStoppingService: () -> Unit = {},
) : ObserverLifecycle {
    private val lifecycleLock = Any()
    private val restartQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private var active: T? = null
    private val sequencer = CaptureRestartSequencer(
        stopPipeline = {
            synchronized(lifecycleLock) {
                active?.let { pipeline ->
                    stopPipeline(pipeline)
                    active = null
                    onActiveChanged(null)
                }
            }
        },
        stopForeground = stopForeground,
        startServiceAndPipeline = {
            start(
                startForeground = startForeground,
                onDeferred = onStartDeferred,
            )
        },
        destroySeam = destroySeam,
        isDesiredOn = isDesiredOn,
        isVisibleOwnerPresent = isVisibleOwnerPresent,
        screenSessionLive = screenSessionLive,
        refreshWithoutStoppingService = refreshWithoutStoppingService,
    )

    override fun restartCaptureForHeldTypes() {
        if (!restartQueued.compareAndSet(false, true)) return
        try {
            asyncExecutor {
                try {
                    sequencer.requestRestart()
                } finally {
                    restartQueued.set(false)
                    onRestartFinished()
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            restartQueued.set(false)
            throw error
        }
    }

    override fun start() {
        if (!restartQueued.get()) start(startForeground, onStartDeferred)
    }

    override fun startWhenAlreadyForeground() {
        if (!restartQueued.get()) start(null, onAlreadyForegroundStartDeferred)
    }

    private fun start(
        startForeground: (() -> Unit)?,
        onDeferred: () -> Unit,
    ) {
        synchronized(lifecycleLock) {
            if (!canStart()) {
                onDeferred()
                return
            }
            // A stop clears this and then waits for the lock, so a start it overtook ends here.
            if (!isDesiredOn()) return
            startForeground?.invoke()
            val current = active
            if (current != null && isRunning(current)) return
            if (current != null) {
                stopPipeline(current)
                active = null
                onActiveChanged(null)
            }
            val pipeline = buildPipeline()
            active = pipeline
            onActiveChanged(pipeline)
            startPipeline(pipeline)
        }
    }

    override fun stop() {
        sequencer.onOwnerStop()
        synchronized(lifecycleLock) {
            active?.let { pipeline ->
                stopPipeline(pipeline)
                active = null
                onActiveChanged(null)
            }
            onStartCancelled()
            stopForeground()
        }
    }
}
