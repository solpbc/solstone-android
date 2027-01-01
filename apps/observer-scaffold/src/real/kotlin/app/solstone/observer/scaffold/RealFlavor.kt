// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import android.content.Context
import app.solstone.platform.work.confirmedJournalId
import app.solstone.platform.work.displayPairing
import app.solstone.platform.work.observeAuthorizedPairing
import app.solstone.observer.harness.AndroidNetworkAvailability
import app.solstone.observer.harness.HarnessController
import app.solstone.observer.harness.ObserverLifecycle
import app.solstone.observer.harness.OpportunisticSync
import app.solstone.observer.harness.RealBacklogStatusReader
import app.solstone.observer.harness.RealBundleExport
import app.solstone.observer.harness.RealEvidenceReader
import app.solstone.observer.harness.RealHeartbeatFreshness
import app.solstone.observer.harness.RealPairProbe
import app.solstone.observer.harness.RealPlStatusProbe
import app.solstone.observer.harness.RealRelayPairProbe
import app.solstone.observer.harness.RealSyncEnqueue
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore
import app.solstone.observer.harness.SourceRuntimeSnapshot
import app.solstone.observer.harness.VisibleCaptureAuthority
import app.solstone.platform.camera.still.SingleHolderCameraLock
import app.solstone.platform.fgs.AndroidPermissionStatusReader
import app.solstone.platform.fgs.captureForegroundTypesFromTokens
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.work.DialDiagnostics
import app.solstone.platform.work.currentPhoneDeviceDescription
import app.solstone.platform.work.segmentDestination
import app.solstone.platform.work.syncStores
import java.nio.file.Path

fun buildObserverFlavor(
    context: Context,
    spec: FormFactorSpec,
    cameraLock: SingleHolderCameraLock,
    lifecycle: ObserverLifecycle,
    sourceSnapshot: () -> SourceRuntimeSnapshot,
    database: SolstonePersistenceDatabase,
    spoolDir: Path,
    visibleCaptureAuthority: VisibleCaptureAuthority,
    hostHooks: ObserverHostHooks = ObserverHostHooks.NoOp,
): SharedObserverFlavor {
    val stores = syncStores(context)
    val external = (context.getExternalFilesDir(null) ?: context.filesDir.resolve("exports-external")).toPath()
    val glowHost = context.applicationContext as? app.solstone.platform.work.GlowWorkerHost
    val currentJournalId = { stores.segmentDestination(context, loadOffline = true).instanceId }
    val evidenceReader = RealEvidenceReader(
        currentJournalId = currentJournalId,
        dao = database.segmentDao(),
        pendingImports = {
            val active = stores.displayPairing(includeOfflineKeyed = true)
            val version = stores.journalVersionStore.load()?.version
            app.solstone.platform.persistence.room.countWaitingImports(
                rows = database.importDao().all(),
                instance = active?.pairing?.instanceId,
                journalVersion = version,
            )
        },
        pendingFolders = hostHooks::foldersPending,
        pendingGlows = { glowHost?.pendingGlows() ?: 0 },
    )
    val syncEnqueue = RealSyncEnqueue(context, spec.stream)
    val networkAvailability = AndroidNetworkAvailability(context)
    val pairProbe = RealPairProbe(
        credentialStore = stores.credentialStore,
        identityStore = stores.identityStore,
        endpointStore = stores.endpointStore,
        journalVersionStore = stores.journalVersionStore,
        coordinator = stores.journalVersionCoordinator,
        mutator = stores.identityMutator,
        relayAccessCoordinator = stores.relayAccessCoordinator,
        journalMarkStore = stores.journalMarkStore,
        journalIdentityCoordinator = stores.journalIdentityCoordinator,
        publisher = stores.publisher,
        dialEvents = DialDiagnostics.events,
        confirmation = stores.journalConfirmationStore,
    )
    val relayPairProbe = RealRelayPairProbe(
        credentialStore = stores.credentialStore,
        identityStore = stores.identityStore,
        journalVersionStore = stores.journalVersionStore,
        coordinator = stores.journalVersionCoordinator,
        mutator = stores.identityMutator,
        relayAccessCoordinator = stores.relayAccessCoordinator,
        endpointStore = stores.endpointStore,
        journalMarkStore = stores.journalMarkStore,
        journalIdentityCoordinator = stores.journalIdentityCoordinator,
        publisher = stores.publisher,
        confirmation = stores.journalConfirmationStore,
    )
    val reconcileExecutor = ReconcileExecutor()
    val importStoreForProbe = app.solstone.platform.persistence.room.ImportCustodyStore(
        app.solstone.platform.work.importStoreRoot(context).toPath(),
        database.importDao(),
    )
    val plStatusProbe = RealPlStatusProbe(
        endpointStore = stores.endpointStore,
        credentialStore = stores.credentialStore,
        identityStore = stores.identityStore,
        coordinator = stores.journalVersionCoordinator,
        relayAccessCoordinator = stores.relayAccessCoordinator,
        mutator = stores.identityMutator,
        localDescriptionProvider = { currentPhoneDeviceDescription(context) },
        dialEvents = DialDiagnostics.events,
        publisher = stores.publisher,
        handshakeGuard = stores.handshakeGuard,
        onReconcileImports = { identity, openClient ->
            val snapshotPairing = app.solstone.core.identity.PairingGeneration(
                identity.instanceId,
                identity.clientCertFingerprint,
            )
            reconcileExecutor.submit {
                runCatching {
                    val confirmed = app.solstone.core.identity.confirmedFor(
                        app.solstone.core.identity.JournalConfirmationPolicy.consults,
                        stores.journalConfirmationStore,
                        identity.clientCertFingerprint,
                    )
                    val refused = stores.pairingRefusalStore?.refusedFor(snapshotPairing) == true
                    if (!confirmed || refused || reconcileExecutor.isClosed) return@runCatching
                    importStoreForProbe.resetReviewItemsForInstanceChange(identity.instanceId)
                    importStoreForProbe.resetUploadSessionsForInstanceChange(identity.instanceId)
                    if (reconcileExecutor.isClosed) return@runCatching
                    if (importStoreForProbe.reviewCandidates(identity.instanceId).isEmpty()) return@runCatching
                    val client = openClient()
                    try {
                        val outcome = app.solstone.platform.work.reconcileReadyToReviewImports(
                            http = client,
                            store = importStoreForProbe,
                            instanceId = identity.instanceId,
                            pairingCurrent = {
                                !reconcileExecutor.isClosed &&
                                    stores.identityMutator.currentPairingGeneration() == snapshotPairing
                            },
                        )
                        if (outcome == app.solstone.platform.work.ImportReconcileOutcome.AUTH_STOP) {
                            stores.pairingRefusalStore?.markRefused(snapshotPairing)
                        }
                    } finally {
                        (client as? java.io.Closeable)?.close()
                    }
                }.onFailure { error ->
                    if (!reconcileExecutor.isClosed) {
                        android.util.Log.w("ImportReconcile", "reconcile failed: ${error.javaClass.simpleName}")
                    }
                }
            }
        },
    )
    val opportunisticSync = OpportunisticSync(
        evidenceReader = evidenceReader,
        syncEnqueue = syncEnqueue,
        networkAvailability = networkAvailability,
        emptySpoolRecovery = { plStatusProbe.probe() },
        onNetworkRecovery = {
            importStoreForProbe.clearRetrySchedule()
            app.solstone.platform.work.ImportUploadWake.notifyNetworkRecovery()
        },
    )
    val controller = HarnessController(
        permissionStatusReader = AndroidPermissionStatusReader(context),
        desiredObservingStore = SharedPreferencesDesiredObservingStore(context),
        cameraLock = cameraLock,
        observerLifecycle = lifecycle,
        heartbeatFreshness = RealHeartbeatFreshness(),
        pairProbe = pairProbe,
        relayPairProbe = relayPairProbe,
        plStatusProbe = plStatusProbe,
        syncEnqueue = syncEnqueue,
        evidenceReader = evidenceReader,
        bundleExport = RealBundleExport(spoolDir, external),
        endpointStore = stores.endpointStore,
        credentialStore = stores.credentialStore,
        identityStore = stores.identityStore,
        sourceSnapshot = sourceSnapshot,
        deviceLabel = spec.deviceLabel,
        currentDeviceLabel = spec.currentDeviceLabel,
        visibleCaptureAuthority = visibleCaptureAuthority,
        isUsableNetworkPresent = networkAvailability::isUsableNow,
        opportunisticSync = opportunisticSync,
        identityMutator = stores.identityMutator,
        publisher = stores.publisher,
        declaredCaptureForegroundTypes = captureForegroundTypesFromTokens(spec.declaredCaptureForegroundTypes),
        hasNetwork = networkAvailability::hasNetwork,
        screenOn = { context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true },
    )
    val backlogStatus = RealBacklogStatusReader(
        currentJournalId = currentJournalId,
        dao = database.segmentDao(),
        plStatus = controller::currentPlStatus,
        identityStore = stores.identityStore,
        coordinator = stores.journalVersionCoordinator,
        imports = realImportBacklog(context, database, stores, controller::pairingFact),
        calendarCapability = { instanceId, caFingerprint ->
            database.calendarDao().capability(instanceId, caFingerprint)?.calendarNotes
        },
        obsidianCapability = hostHooks::obsidianCapability,
        screenshotsCapability = hostHooks::screenshotsCapability,
        pendingFolders = hostHooks::foldersPending,
        pendingGlows = { glowHost?.pendingGlows() ?: 0 },
        glowsHeld = { glowHost?.glowsHeldForJournal() == true },
        activelyTransferring = { app.solstone.platform.work.SyncTransferActivity.tracker.isActivelyTransferring() },
        present = controller::presentConnection,
        publisher = stores.publisher,
        keyedJournal = {
            stores.displayPairing(includeOfflineKeyed = true)?.takeIf { it.keyed }
                ?.let { it.pairing.instanceId to it.caChainFingerprint }
        },
        lastDelivery = { stores.journalDeliveryStore?.last() },
        obsidianHoldsBack = hostHooks::obsidianHoldsBack,
        foldersHoldBack = hostHooks::foldersHoldBack,
        screenshotsHoldsBack = hostHooks::screenshotsHoldsBack,
        calendarHoldsBack = hostHooks::calendarHoldsBack,
        glowsHoldBack = { glowHost?.holdsBackGlows() == true },
        foldersHasRefused = hostHooks::foldersHasRefused,
        screenshotsHasRefused = hostHooks::screenshotsHasRefused,
        obsidianHasRefused = hostHooks::obsidianHasRefused,
        glowsHasRefused = { glowHost?.hasRefusedGlows() == true },
    )
    return SharedObserverFlavor(
        controller = controller,
        backlogStatus = backlogStatus,
        opportunisticSync = opportunisticSync,
        journalConfirmation = stores.journalConfirmationStore,
        committedJournalId = { stores.confirmedJournalId() },
        observePairingChanges = { onChange -> stores.observeAuthorizedPairing(onChange) },
        onClose = reconcileExecutor::close,
    )
}

/** What the app shows about owner-shared imports, read from the import store and the pairing. */
internal fun realImportBacklog(
    context: Context,
    database: SolstonePersistenceDatabase,
    stores: app.solstone.platform.work.SyncStores,
    pairingFact: () -> app.solstone.core.diagnostics.PairingFact,
): () -> app.solstone.observer.harness.HarnessImportBacklog {
    val store = app.solstone.platform.persistence.room.ImportCustodyStore(
        app.solstone.platform.work.importStoreRoot(context).toPath(),
        database.importDao(),
    )
    return realImportBacklog(store, stores, pairingFact)
}

internal fun realImportBacklog(
    store: app.solstone.platform.persistence.room.ImportCustodyStore,
    stores: app.solstone.platform.work.SyncStores,
    pairingFact: () -> app.solstone.core.diagnostics.PairingFact,
): () -> app.solstone.observer.harness.HarnessImportBacklog = {
    val active = stores.displayPairing(includeOfflineKeyed = true)
    val record = stores.journalVersionStore.load()
    val items = store.items(active?.pairing?.instanceId, record?.version)
    val fact = pairingFact()
    val breakdown = app.solstone.platform.work.classifyImportBacklog(
        active = active,
        versionRecord = record,
        items = items,
        paired = active != null || fact != app.solstone.core.diagnostics.PairingFact.UNPAIRED,
        pairingIncomplete = fact == app.solstone.core.diagnostics.PairingFact.INCOMPLETE,
        pairingRevoked = fact == app.solstone.core.diagnostics.PairingFact.REVOKED,
        awaitingConfirmation = false,
        refusedInStore = active != null && (stores.pairingRefusalStore?.refusedFor(active.pairing) ?: false),
    )
    app.solstone.observer.harness.HarnessImportBacklog(
        pendingCount = breakdown.deliverableWaitingCount,
        attentionCount = breakdown.attentionCount,
        pairingIncomplete = breakdown.pairingIncomplete,
        refused = breakdown.refused,
        gate = breakdown.effectiveGate,
        sending = breakdown.sending,
        lastDelivery = store.lastDelivery(),
        currentInstanceId = active?.pairing?.instanceId,
        reviewCount = breakdown.reviewCount,
        heldForJournal = breakdown.heldForJournal,
    )
}
