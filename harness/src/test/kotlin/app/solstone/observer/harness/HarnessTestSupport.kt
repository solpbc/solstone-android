// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.model.QueueState
import app.solstone.core.model.SilencedFact
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.sources.ContinuousSourceEngine
import app.solstone.core.sources.EmissionSink
import app.solstone.core.sources.SourceCondition
import app.solstone.platform.camera.still.CameraLock
import app.solstone.platform.fgs.PermissionStatus
import app.solstone.platform.fgs.PermissionStatusReader

internal fun grantedPermissions(): PermissionStatus =
    PermissionStatus(
        microphoneGranted = true,
        cameraGranted = true,
        locationGranted = true,
        notificationsGranted = true,
    )

internal class FakeLifecycle : ObserverLifecycle {
    var starts = 0
    var stops = 0
    var restarts = 0
    var onStart: () -> Unit = {}
    var onStop: () -> Unit = {}

    override fun start() {
        onStart()
        starts += 1
    }

    override fun stop() {
        onStop()
        stops += 1
    }

    override fun restartCaptureForHeldTypes() {
        restarts += 1
    }
}

internal class MutablePermissionReader(var status: PermissionStatus) : PermissionStatusReader {
    override fun read(): PermissionStatus = status
}

internal class FakeDesiredObservingStore(initial: Boolean = false) : DesiredObservingStore {
    var current = initial

    override fun isDesiredOn(): Boolean = current

    override fun setDesiredOn(on: Boolean) {
        current = on
    }
}

internal class FakeVisibleCaptureAuthority(var present: Boolean = true) : VisibleCaptureAuthority {
    override fun isVisibleOwnerPresent(): Boolean = present
}

internal class FakeEndpointStore(var endpoint: DirectEndpoint? = null) : EndpointStore {
    override fun save(endpoint: DirectEndpoint) {
        this.endpoint = endpoint
    }

    override fun load(): DirectEndpoint? = endpoint

    override fun clear() {
        endpoint = null
    }
}

internal class FakeCredentialStore(var credential: ClientCredential? = null) : ClientCredentialStore {
    override fun save(credential: ClientCredential) {
        this.credential = credential
    }

    override fun load(): ClientCredential? = credential

    override fun clear() {
        credential = null
    }
}

internal class FakeIdentityStore(var home: PairedHome? = null) : IdentityStore {
    override fun save(home: PairedHome) {
        this.home = home
    }

    override fun load(): PairedHome? = home

    override fun clear() {
        home = null
    }
}

internal open class RecordingCameraLock : CameraLock {
    var held = false
    val events = mutableListOf<String>()

    override fun tryAcquire(): Boolean {
        events += "acquire"
        return if (held) {
            false
        } else {
            held = true
            true
        }
    }

    override fun release() {
        events += "release"
        held = false
    }
}

internal class FakeEvidenceReader(
    private val segments: List<HarnessEvidenceSegment> = emptyList(),
    sync: HarnessSyncState = HarnessSyncState(0, null, null),
) : EvidenceReader {
    var pendingCountValue: Int = sync.pendingCount
    var failPendingCount: Boolean = false
    private val syncState = sync

    override fun listEvidence(): List<HarnessEvidenceSegment> = segments

    override fun pendingCount(): Int {
        if (failPendingCount) error("pending failed")
        return pendingCountValue
    }

    override fun syncState(): HarnessSyncState = syncState.copy(pendingCount = pendingCountValue)
}

internal class RecordingSyncEnqueue : SyncEnqueue {
    var calls = 0
    var enqueuePeriodicCalls = 0
    var enqueueNowFailure: Throwable? = null

    override fun enqueuePeriodic() {
        enqueuePeriodicCalls += 1
    }

    override fun enqueueNow() {
        calls += 1
        enqueueNowFailure?.let { throw it }
    }
}

internal class FakeNetworkAvailability : NetworkAvailability {
    var startCalls = 0
    var stopCalls = 0
    var failOnStart = false
    var usableNow = true
    private var callback: (() -> Unit)? = null
    private var lostCallback: (() -> Unit)? = null

    override fun start(onUsableNetwork: () -> Unit) {
        start(onUsableNetwork, onNetworkLost = {})
    }

    override fun start(onUsableNetwork: () -> Unit, onNetworkLost: () -> Unit) {
        startCalls += 1
        if (failOnStart) error("network registration failed")
        callback = onUsableNetwork
        lostCallback = onNetworkLost
    }

    override fun stop() {
        stopCalls += 1
        callback = null
        lostCallback = null
    }

    override fun isUsableNow(): Boolean = usableNow

    fun triggerUsableNetwork() {
        callback?.invoke()
    }

    fun triggerNetworkLost() {
        lostCallback?.invoke()
    }
}

internal data class Fixture(
    val controller: HarnessController,
    val permissions: MutablePermissionReader,
    val lifecycle: FakeLifecycle,
    val heartbeat: MutableHeartbeat,
    val desiredStore: FakeDesiredObservingStore,
    val cameraLock: RecordingCameraLock,
    val sync: RecordingSyncEnqueue,
    val endpointStore: FakeEndpointStore,
    val credentialStore: FakeCredentialStore,
    val identityStore: FakeIdentityStore,
    val networkAvailability: FakeNetworkAvailability?,
    val opportunisticSync: OpportunisticSync?,
)

internal class MutableHeartbeat(
    var fresh: Boolean = true,
    var startEvidence: Boolean = true,
) : HeartbeatFreshness {
    override fun isFresh(): Boolean = fresh

    override fun hasStartEvidence(): Boolean = startEvidence
}

internal fun fixture(
    permissionStatus: PermissionStatus = grantedPermissions(),
    cameraLock: RecordingCameraLock = RecordingCameraLock(),
    pairProbe: PairProbe = PairProbe { _, _ ->
        HarnessPairProbeResult(true, 200, 200, "ok", "home", "10.0.0.2", 7657)
    },
    relayPairProbe: RelayPairProbe = RelayPairProbe { link, _ ->
        HarnessPairProbeResult(true, 200, 200, "", "home", link.relayOrigin ?: "link.solstone.app", 443)
    },
    plStatusProbe: PlStatusProbe = PlStatusProbe { HarnessPlStatus.NotPaired },
    evidenceReader: EvidenceReader = FakeEvidenceReader(),
    bundleExport: BundleExport = BundleExport { HarnessExportResult("source", "dest", 0) },
    snapshot: SourceRuntimeSnapshot = SourceRuntimeSnapshot(
        engineRunning = true,
        providerEmitting = true,
        storageOk = true,
        silenced = SilencedFact.NOT_SILENCED,
    ),
    endpointStore: FakeEndpointStore = FakeEndpointStore(DirectEndpoint("10.0.0.2", 7657)),
    credentialStore: FakeCredentialStore = FakeCredentialStore(credential()),
    identityStore: FakeIdentityStore = FakeIdentityStore(pairedHome()),
    desiredStore: FakeDesiredObservingStore = FakeDesiredObservingStore(),
    visibleCaptureAuthority: VisibleCaptureAuthority = FakeVisibleCaptureAuthority(present = true),
    networkAvailability: FakeNetworkAvailability? = null,
    isUsableNetworkPresent: () -> Boolean = { networkAvailability?.usableNow ?: true },
    sourceSnapshotProvider: (() -> SourceRuntimeSnapshot)? = null,
    diag: (String) -> Unit = {},
    awakeMs: () -> Long = { System.nanoTime() / 1_000_000 },
    realtimeMs: () -> Long = awakeMs,
    screenOn: () -> Boolean = { false },
    foregroundServiceLive: () -> Boolean = { false },
    publisher: app.solstone.core.identity.PairingPublisher? = null,
    identityMutator: app.solstone.core.identity.IdentityMutator? = null,
    consultsConfirmation: () -> Boolean = { true },
    hasNetwork: () -> Boolean = { true },
): Fixture {
    val permissions = MutablePermissionReader(permissionStatus)
    val lifecycle = FakeLifecycle()
    val heartbeat = MutableHeartbeat()
    val sync = RecordingSyncEnqueue()
    val opportunisticSync = networkAvailability?.let {
        OpportunisticSync(evidenceReader, sync, it)
    }
    return Fixture(
        controller = HarnessController(
            permissionStatusReader = permissions,
            desiredObservingStore = desiredStore,
            cameraLock = cameraLock,
            observerLifecycle = lifecycle,
            heartbeatFreshness = heartbeat,
            pairProbe = pairProbe,
            relayPairProbe = relayPairProbe,
            plStatusProbe = plStatusProbe,
            syncEnqueue = sync,
            evidenceReader = evidenceReader,
            bundleExport = bundleExport,
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = identityStore,
            sourceSnapshot = sourceSnapshotProvider ?: { snapshot },
            deviceLabel = "watch",
            visibleCaptureAuthority = visibleCaptureAuthority,
            isUsableNetworkPresent = isUsableNetworkPresent,
            opportunisticSync = opportunisticSync,
            diag = diag,
            awakeMs = awakeMs,
            realtimeMs = realtimeMs,
            screenOn = screenOn,
            foregroundServiceLive = foregroundServiceLive,
            publisher = publisher,
            identityMutator = identityMutator,
            consultsConfirmation = consultsConfirmation,
            hasNetwork = hasNetwork,
        ),
        permissions = permissions,
        lifecycle = lifecycle,
        heartbeat = heartbeat,
        desiredStore = desiredStore,
        cameraLock = cameraLock,
        sync = sync,
        endpointStore = endpointStore,
        credentialStore = credentialStore,
        identityStore = identityStore,
        networkAvailability = networkAvailability,
        opportunisticSync = opportunisticSync,
    )
}

internal fun pairedHome(
    state: IdentityState = IdentityState.PAIRED,
    instanceId: String = "home-1",
    relayOrigin: String? = null,
): PairedHome =
    PairedHome(
        instanceId = instanceId,
        homeLabel = "home",
        relayOrigin = relayOrigin,
        caChainFingerprint = "sha256:ca",
        clientCertFingerprint = "sha256:client",
        observerHandle = "watch-1",
        deviceToken = null,
        expiresAt = null,
        state = state,
    )

internal fun credential(): ClientCredential =
    ClientCredential("private", "cert", listOf("ca"))

internal fun evidenceSegment(
    id: String,
    stream: String,
    state: QueueState = QueueState.SEALED,
    dirSegment: String = "120000_300",
): HarnessEvidenceSegment =
    HarnessEvidenceSegment(
        id = id,
        day = "20260617",
        stream = stream,
        segment = "120000_300",
        dirSegment = dirSegment,
        state = state,
        byteSize = 10,
        sealedAt = 20,
        files = listOf(HarnessEvidenceFile("audio", "audio.m4a", "audio/mp4", "sha", 10)),
    )

internal fun validPairLink(): String {
    val bytes = ByteArray(40)
    bytes[0] = 0x04
    bytes[1] = 0x01
    bytes[2] = 10
    bytes[3] = 0
    bytes[4] = 0
    bytes[5] = 2
    bytes[6] = 0x1d
    bytes[7] = 0xe9.toByte()
    for (i in 8 until bytes.size) {
        bytes[i] = i.toByte()
    }
    return "https://go.solstone.app/p#${crockfordEncode(bytes)}"
}

private fun crockfordEncode(bytes: ByteArray): String {
    val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    val out = StringBuilder()
    var buffer = 0
    var bits = 0
    bytes.forEach { raw ->
        buffer = (buffer shl 8) or (raw.toInt() and 0xff)
        bits += 8
        while (bits >= 5) {
            bits -= 5
            out.append(alphabet[(buffer shr bits) and 31])
            buffer = buffer and ((1 shl bits) - 1)
        }
    }
    if (bits > 0) {
        out.append(alphabet[(buffer shl (5 - bits)) and 31])
    }
    return out.toString()
}

internal class FakeSourceEngine(
    var conditionValue: SourceCondition = SourceCondition(
        desiredOn = true,
        running = false,
        available = true,
        needsAttention = false,
        paused = false,
        silenced = SilencedFact.NOT_SILENCED,
    ),
    var throwOnCondition: Throwable? = null,
    var throwOnStart: Throwable? = null,
    var throwOnStop: Throwable? = null,
) : ContinuousSourceEngine {
    var startCalls = 0
    var stopCalls = 0
    var lastSink: EmissionSink? = null

    override fun start(sink: EmissionSink) {
        lastSink = sink
        throwOnStart?.let { throw it }
        startCalls += 1
        conditionValue = conditionValue.copy(running = true)
    }

    override fun stop() {
        throwOnStop?.let { throw it }
        stopCalls += 1
        conditionValue = conditionValue.copy(running = false)
    }

    override fun condition(): SourceCondition {
        throwOnCondition?.let { throw it }
        return conditionValue
    }
}

/**
 * A registry whose sources the owner has **turned on**.
 *
 * ⚠ The wish store defaults to an explicit `On` per registration rather than empty, because an
 * empty store now means *the owner has expressed nothing*, and such a source is `ready to set up`
 * and deliberately not actuated. Almost every test here is about something else and means "a source
 * that is on", so that is what this gives them. ✅ A test that is genuinely about first run passes
 * its own empty store.
 */
internal fun sourceRegistry(
    f: Fixture = fixture(),
    registrations: List<SourceRegistration>,
    main: MainPoster = MainPoster { it() },
    wishStore: SourceWishStore = InMemorySourceWishStore(
        registrations.associate { it.sourceId to SourceWish.On },
    ),
): SourceRegistry = SourceRegistry(f.controller, registrations, main, wishStore)
