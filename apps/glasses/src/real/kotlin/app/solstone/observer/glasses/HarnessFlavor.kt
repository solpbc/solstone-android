// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.glasses

import android.content.Context
import app.solstone.core.diagnostics.DiagEvent
import app.solstone.core.sources.GLASSES_STREAM
import app.solstone.observer.harness.AndroidNetworkAvailability
import app.solstone.observer.harness.HarnessController
import app.solstone.observer.harness.OpportunisticSync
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
import app.solstone.platform.power.AndroidDeviceFingerprintProvider
import app.solstone.platform.power.OemGuidanceCatalog
import app.solstone.platform.work.segmentDestination
import app.solstone.platform.work.syncStores
import java.nio.file.Path

fun createGlassesHarnessFlavor(
    context: Context,
    cameraLock: SingleHolderCameraLock,
    lifecycle: app.solstone.observer.harness.ObserverLifecycle,
    sourceSnapshot: () -> SourceRuntimeSnapshot,
    database: SolstonePersistenceDatabase,
    spoolDir: Path,
    visibleCaptureAuthority: VisibleCaptureAuthority,
): GlassesHarnessFlavor {
    val stores = syncStores(context)
    val external = (context.getExternalFilesDir(null) ?: context.filesDir.resolve("exports-external")).toPath()
    val guidance = OemGuidanceCatalog.select(AndroidDeviceFingerprintProvider().fingerprint())
    val evidenceReader = RealEvidenceReader(database.segmentDao(), currentJournalId = { stores.segmentDestination(context).instanceId })
    val syncEnqueue = RealSyncEnqueue(context, GLASSES_STREAM)
    val packaged = RealAudioFeedback(context)
    val networkAvailability = AndroidNetworkAvailability(context)
    val opportunisticSync = OpportunisticSync(
        evidenceReader = evidenceReader,
        syncEnqueue = syncEnqueue,
        networkAvailability = networkAvailability,
        failureReporter = { message, throwable ->
            GlassesDiagLog.emit(DiagEvent.CaughtException(site = "opportunistic-sync:$message", type = throwable.javaClass.simpleName))
        },
    )
    return GlassesHarnessFlavor(
        controller = HarnessController(
            permissionStatusReader = AndroidPermissionStatusReader(context),
            desiredObservingStore = SharedPreferencesDesiredObservingStore(context),
            cameraLock = cameraLock,
            observerLifecycle = lifecycle,
            heartbeatFreshness = RealHeartbeatFreshness(),
            pairProbe = RealPairProbe(stores.credentialStore, stores.identityStore, stores.endpointStore, publisher = stores.publisher, confirmation = stores.journalConfirmationStore),
            relayPairProbe = RealRelayPairProbe(stores.credentialStore, stores.identityStore, endpointStore = stores.endpointStore, publisher = stores.publisher, confirmation = stores.journalConfirmationStore),
            plStatusProbe = RealPlStatusProbe(stores.endpointStore, stores.credentialStore, stores.identityStore, publisher = stores.publisher, handshakeGuard = stores.handshakeGuard),
            syncEnqueue = syncEnqueue,
            evidenceReader = evidenceReader,
            bundleExport = RealBundleExport(spoolDir, external),
            endpointStore = stores.endpointStore,
            credentialStore = stores.credentialStore,
            identityStore = stores.identityStore,
            sourceSnapshot = sourceSnapshot,
            deviceLabel = "solstone glasses",
            visibleCaptureAuthority = visibleCaptureAuthority,
            isUsableNetworkPresent = networkAvailability::isUsableNow,
            opportunisticSync = opportunisticSync,
            identityMutator = stores.identityMutator,
            publisher = stores.publisher,
            diag = { GlassesDiagLog.appendRaw(it) },
            declaredCaptureForegroundTypes = captureForegroundTypesFromTokens(GLASSES_DECLARED_CAPTURE_FOREGROUND_TYPES),
        ),
        audioFeedback = if (guidance.id == "rokid") {
            RokidTtsAudioFeedback(
                speaker = AndroidRokidTtsSpeaker(context),
                fallback = packaged,
                diag = GlassesDiagLog::appendRaw,
            )
        } else {
            packaged
        },
        oemGuidance = guidance,
        isUsableNetworkPresent = networkAvailability::isUsableNow,
    )
}
