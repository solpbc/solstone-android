// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.PersistenceIssue
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.model.QueueState
import app.solstone.core.model.SilencedFact
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.platform.persistence.room.EventRow
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentDaoWithoutIntake
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SyncStateRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HarnessSnapshotReadTest {
    private class CountingIdentityStore(private var value: PairedHome?) : IdentityStore {
        var loadCount = 0
        override fun load(): PairedHome? {
            loadCount++
            return value
        }
        override fun save(home: PairedHome) { value = home }
        override fun clear() { value = null }
    }

    private class CountingCredentialStore(private var value: ClientCredential?) : ClientCredentialStore {
        var loadCount = 0
        override fun load(): ClientCredential? {
            loadCount++
            return value
        }
        override fun save(credential: ClientCredential) { value = credential }
        override fun clear() { value = null }
    }

    private class CountingEndpointStore(private var value: app.solstone.core.pl.DirectEndpoint?) : EndpointStore {
        var loadCount = 0
        override fun load(): app.solstone.core.pl.DirectEndpoint? {
            loadCount++
            return value
        }
        override fun save(endpoint: app.solstone.core.pl.DirectEndpoint) { value = endpoint }
        override fun clear() { value = null }
    }

    private class MutableSnapshotPublisher(
        @Volatile var snapshot: PairingGraphSnapshot,
    ) : PairingPublisher {
        override fun currentSnapshot(): PairingGraphSnapshot = snapshot
        override fun subscribe(observer: (PairingGraphSnapshot) -> Unit): SubscriptionHandle = SubscriptionHandle {}
        override fun <T> withMutationBoundary(block: () -> T): T = block()
        override fun acquireDirectLease(): PairingLease.Direct? = null
        override fun acquireRelayLease(): PairingLease.Relay? = null
        override fun validateLease(lease: PairingLease): Boolean = false
        override fun installOrReplace(
            home: PairedHome,
            credential: ClientCredential,
            directEndpoint: DirectEndpoint?,
            isDirectAssociated: Boolean,
            provenance: PairingProvenance,
            directEndpoints: List<DirectEndpoint>,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun replaceDirectEndpoints(
            expected: PairingGraphSnapshot.Committed,
            endpoints: List<DirectEndpoint>,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun updateRelayAccess(
            expectedPairing: PairingGeneration,
            relayOrigin: String,
            deviceToken: String,
            expiresAt: String?,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun revokeRelayAccess(expectedPairing: PairingGeneration): GraphMutationResult =
            GraphMutationResult.Conflict("unused")
        override fun forget(): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun associateDirectIfProven(
            expectedPairing: PairingGeneration,
            endpoint: DirectEndpoint,
            proof: () -> Boolean,
        ): Boolean = false
    }

    private fun home(
        instanceId: String = "home-1",
        certFp: String = "sha256:cert-1",
        caFp: String = "sha256:ca-1",
        state: IdentityState = IdentityState.PAIRED,
        relayOrigin: String? = null,
    ): PairedHome = PairedHome(
        instanceId = instanceId,
        homeLabel = "home",
        relayOrigin = relayOrigin,
        caChainFingerprint = caFp,
        clientCertFingerprint = certFp,
        observerHandle = "phone",
        deviceToken = if (relayOrigin != null) "tok-1" else null,
        expiresAt = null,
        state = state,
    )

    private fun committed(
        home: PairedHome,
        hasDirectEndpoint: Boolean,
        seq: Long = 1L,
    ): PairingGraphSnapshot.Committed = PairingGraphSnapshot.Committed(
        sequenceNumber = seq,
        revisions = GraphRevisions(seq, seq, seq),
        home = home,
        hasDirectEndpoint = hasDirectEndpoint,
        directAssociated = hasDirectEndpoint,
        relayLiveEligible = home.relayOrigin != null && home.deviceToken != null,
        directEndpoint = if (hasDirectEndpoint) DirectEndpoint("10.0.0.2", 7657) else null,
    )

    private fun controllerFor(
        publisher: PairingPublisher?,
        identityStore: IdentityStore,
        credentialStore: ClientCredentialStore,
        endpointStore: EndpointStore,
        plStatusProbe: PlStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
        identityMutator: IdentityMutator? = null,
        nowMs: () -> Long = { 10_000L },
    ): HarnessController = HarnessController(
        permissionStatusReader = MutablePermissionReader(grantedPermissions()),
        desiredObservingStore = FakeDesiredObservingStore(),
        cameraLock = RecordingCameraLock(),
        observerLifecycle = FakeLifecycle(),
        heartbeatFreshness = MutableHeartbeat(),
        pairProbe = PairProbe { _, _ -> error("unused") },
        relayPairProbe = RelayPairProbe { _, _ -> error("unused") },
        plStatusProbe = plStatusProbe,
        syncEnqueue = RecordingSyncEnqueue(),
        evidenceReader = FakeEvidenceReader(),
        bundleExport = BundleExport { error("unused") },
        endpointStore = endpointStore,
        credentialStore = credentialStore,
        identityStore = identityStore,
        sourceSnapshot = {
            SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = false,
                storageOk = true,
                silenced = SilencedFact.NOT_SILENCED,
            )
        },
        deviceLabel = "phone",
        visibleCaptureAuthority = FakeVisibleCaptureAuthority(present = true),
        isUsableNetworkPresent = { true },
        awakeMs = nowMs,
        realtimeMs = nowMs,
        publisher = publisher,
        identityMutator = identityMutator,
    )

    @Test
    fun controllerWithPublisherAvoidsKeystoreLoadsAcrossCommittedAndAbsentSnapshots() {
        val cases = listOf(
            Triple(home(state = IdentityState.PAIRED, relayOrigin = null), true, "paired-direct"),
            Triple(home(state = IdentityState.PAIRED, relayOrigin = "https://relay.example"), true, "paired-both"),
            Triple(home(state = IdentityState.PAIRED, relayOrigin = "https://relay.example"), false, "paired-relay"),
            Triple(home(state = IdentityState.PAIRED, relayOrigin = null), false, "paired-unrouted"),
            Triple(home(state = IdentityState.REVOKED, relayOrigin = null), true, "revoked-direct"),
        )

        for ((paired, hasEndpoint, label) in cases) {
            val idStore = CountingIdentityStore(paired)
            val credStore = CountingCredentialStore(credential())
            val epStore = CountingEndpointStore(if (hasEndpoint) app.solstone.core.pl.DirectEndpoint("10.0.0.2", 7657) else null)
            val pub = MutableSnapshotPublisher(committed(paired, hasEndpoint))

            var clock = 10_000L
            val withPub = controllerFor(pub, idStore, credStore, epStore, nowMs = { clock })
            val pubInputs = withPub.globalFactInputs()
            withPub.currentPlStatus()
            withPub.checkIfDue()
            withPub.presentConnection(pendingCount = 0)

            assertEquals(0, idStore.loadCount, "$label: identityStore.load should not run with publisher")
            assertEquals(0, credStore.loadCount, "$label: credentialStore.load should not run with publisher")
            assertEquals(0, epStore.loadCount, "$label: endpointStore.load should not run with publisher")

            val legacy = controllerFor(null, idStore, credStore, epStore, nowMs = { clock })
            val legacyInputs = legacy.globalFactInputs()
            assertEquals(legacyInputs, pubInputs, "$label: globalFactInputs parity mismatch")
        }

        val absentId = CountingIdentityStore(null)
        val absentCred = CountingCredentialStore(null)
        val absentEp = CountingEndpointStore(null)
        val absentPub = MutableSnapshotPublisher(PairingGraphSnapshot.Absent(1L))
        val absentController = controllerFor(absentPub, absentId, absentCred, absentEp)
        val absentInputs = absentController.globalFactInputs()
        absentController.currentPlStatus()
        absentController.presentConnection(0)

        assertEquals(0, absentId.loadCount)
        assertEquals(0, absentCred.loadCount)
        assertEquals(0, absentEp.loadCount)
        assertFalse(absentInputs.credentialPresent)
        assertFalse(absentInputs.endpointPresent)
        assertFalse(absentInputs.relayOriginPresent)
        assertNull(absentInputs.identityState)
        assertTrue(absentInputs.identityPersistenceOk)
    }

    @Test
    fun publisherSnapshotMutationInvalidatesRoutineProbeAndResetsConnectionWithoutStoreLoads() {
        var probes = 0
        var clock = 10_000L
        val idStore = CountingIdentityStore(null)
        val credStore = CountingCredentialStore(null)
        val epStore = CountingEndpointStore(null)
        val pub = MutableSnapshotPublisher(committed(home(instanceId = "home-1", certFp = "sha256:c1"), true, seq = 1L))
        val controller = controllerFor(
            publisher = pub,
            identityStore = idStore,
            credentialStore = credStore,
            endpointStore = epStore,
            plStatusProbe = PlStatusProbe {
                probes++
                HarnessPlStatus.Reachable(200)
            },
            nowMs = { clock },
        )

        controller.currentPlStatus()
        assertEquals(1, probes)
        assertEquals(PresentedConnection.CONNECTED, controller.presentConnection(0).connection)

        // Same snapshot: no re-probe
        clock += 5_000L
        assertFalse(controller.checkIfDue())
        assertEquals(1, probes)

        // Cert fingerprint change invalidates routineProbeKey and resets connection episode
        pub.snapshot = committed(home(instanceId = "home-1", certFp = "sha256:c2"), true, seq = 2L)
        assertEquals(PresentedConnection.CONNECTING, controller.presentConnection(0).connection)
        assertTrue(controller.checkIfDue())
        assertEquals(2, probes)

        // Instance change invalidates again
        pub.snapshot = committed(home(instanceId = "home-2", certFp = "sha256:c2"), true, seq = 3L)
        assertTrue(controller.checkIfDue())
        assertEquals(3, probes)

        // PAIRED -> REVOKED invalidates again
        pub.snapshot = committed(home(instanceId = "home-2", certFp = "sha256:c2", state = IdentityState.REVOKED), true, seq = 4L)
        assertTrue(controller.checkIfDue())
        assertEquals(4, probes)

        // REVOKED -> Absent invalidates again
        pub.snapshot = PairingGraphSnapshot.Absent(5L)
        assertTrue(controller.checkIfDue())
        assertEquals(5, probes)

        assertEquals(0, idStore.loadCount)
        assertEquals(0, credStore.loadCount)
        assertEquals(0, epStore.loadCount)
    }

    @Test
    fun uncertainSnapshotFallsBackToDirectStoresAndMarksPersistenceNotOk() {
        val pub = MutableSnapshotPublisher(
            PairingGraphSnapshot.Uncertain(1L, PersistenceIssue.PERSISTENCE_FAILED),
        )
        val idStore = CountingIdentityStore(home(state = IdentityState.PAIRED))
        val credStore = CountingCredentialStore(null)
        val epStore = CountingEndpointStore(app.solstone.core.pl.DirectEndpoint("10.0.0.2", 7657))

        val controllerWithoutMutator = controllerFor(pub, idStore, credStore, epStore, identityMutator = null)
        val inputs = controllerWithoutMutator.globalFactInputs()

        assertEquals(1, idStore.loadCount)
        assertEquals(1, credStore.loadCount)
        assertEquals(1, epStore.loadCount)
        assertFalse(inputs.credentialPresent)
        assertTrue(inputs.endpointPresent)
        assertEquals(IdentityState.PAIRED, inputs.identityState)
        assertFalse(inputs.identityPersistenceOk)

        val revokedIdStore = CountingIdentityStore(home(state = IdentityState.REVOKED))
        val revokedCredStore = CountingCredentialStore(null)
        val revokedEpStore = CountingEndpointStore(null)
        val revokedInputs = controllerFor(pub, revokedIdStore, revokedCredStore, revokedEpStore).globalFactInputs()
        assertEquals(1, revokedIdStore.loadCount)
        assertEquals(1, revokedCredStore.loadCount)
        assertEquals(1, revokedEpStore.loadCount)
        assertEquals(IdentityState.REVOKED, revokedInputs.identityState)
        assertFalse(revokedInputs.credentialPresent)
        assertFalse(revokedInputs.identityPersistenceOk)
    }

    @Test
    fun backlogStatusReaderUsesPublisherSnapshotAndNeverFallsBackToIdentityStoreOnAbsentOrUncertain() {
        val versionStore = object : JournalVersionStore {
            private var record: JournalVersionRecord? = JournalVersionRecord("inst-1", "sha256:ca-1", "0.9.9")
            override fun load(): JournalVersionRecord? = record
            override fun save(record: JournalVersionRecord) { this.record = record }
            override fun clear() { record = null }
        }
        val coordinator = JournalVersionRefreshCoordinator(versionStore)
        val throwingIdentityStore = object : IdentityStore {
            override fun load(): PairedHome? = error("identityStore.load must not be called when publisher is provided")
            override fun save(home: PairedHome) = error("unused")
            override fun clear() = error("unused")
        }
        val dao = object : SegmentDaoWithoutIntake() {
            override fun insertReceipt(receipt: app.solstone.platform.persistence.room.WatchBundleReceiptRow) = Unit
            override fun receiptByBundleId(bundleId: String): app.solstone.platform.persistence.room.WatchBundleReceiptRow? = null
            override fun insertSegment(segment: SegmentRow) = Unit
            override fun insertFiles(files: List<SegmentFileRow>) = Unit
            override fun insertEvents(events: List<EventRow>) = Unit
            override fun segmentsByState(state: QueueState): List<SegmentRow> = emptyList()
            override fun segmentsForDrain(stream: String): List<SegmentRow> = emptyList()
            override fun segmentsByDay(day: String): List<SegmentRow> = emptyList()
            override fun segmentById(id: String): SegmentRow? = null
            override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
            override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = emptyList()
            override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = 0
            override fun recordUploaded(id: String): Int = 0
            override fun recordFailure(id: String, code: Int?, error: String?): Int = 0
            override fun upsertSyncState(row: SyncStateRow) = Unit
            override fun syncState(): SyncStateRow? = null
            override fun pendingCount(stream: String, homeInstanceId: String?): Int = if (stream == CALENDAR_STREAM) 2 else 0
            override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
            override fun segmentState(id: String): QueueState? = null
            override fun updateState(id: String, state: QueueState): Int = 0
            override fun deleteFilesBySegmentId(segmentId: String): Int = 0
            override fun deleteFilesBySegmentIds(segmentIds: List<String>): Int = 0
        }
        val pub = MutableSnapshotPublisher(committed(home(instanceId = "inst-1", caFp = "sha256:ca-1"), true))
        val reader = RealBacklogStatusReader(
            dao = dao,
            plStatus = { HarnessPlStatus.Reachable(200) },
            identityStore = throwingIdentityStore,
            coordinator = coordinator,
            calendarCapability = { _, _ -> 0 },
            publisher = pub,
        )

        val committedStatus = reader.read()
        assertEquals("0.9.9", committedStatus.journalVersion?.version)
        assertTrue(committedStatus.calendarHeldForJournal)
        assertEquals(0, committedStatus.pendingCount)

        pub.snapshot = PairingGraphSnapshot.Absent(2L)
        val absentStatus = reader.read()
        assertNull(absentStatus.journalVersion)
        assertFalse(absentStatus.calendarHeldForJournal)
        assertEquals(2, absentStatus.pendingCount)

        pub.snapshot = PairingGraphSnapshot.Uncertain(3L, PersistenceIssue.PERSISTENCE_FAILED)
        val uncertainStatus = reader.read()
        assertNull(uncertainStatus.journalVersion)
        assertFalse(uncertainStatus.calendarHeldForJournal)
        assertEquals(2, uncertainStatus.pendingCount)

        // A keyed pairing speaks for the journal only when there is certainly no older one.
        val keyedReader = RealBacklogStatusReader(
            dao = dao,
            plStatus = { HarnessPlStatus.Reachable(200) },
            identityStore = throwingIdentityStore,
            coordinator = coordinator,
            calendarCapability = { instance, _ -> if (instance == "inst-1") 0 else null },
            publisher = pub,
            keyedJournal = { "inst-1" to "sha256:ca-1" },
        )
        assertNull(keyedReader.read().journalVersion)
        pub.snapshot = PairingGraphSnapshot.Absent(4L)
        val keyedStatus = keyedReader.read()
        assertEquals("0.9.9", keyedStatus.journalVersion?.version)
        assertTrue(keyedStatus.calendarHeldForJournal)
        assertEquals(0, keyedStatus.pendingCount)

        // Legacy null-publisher fallback still reads identityStore.
        val legacyStore = CountingIdentityStore(home(instanceId = "inst-1", caFp = "sha256:ca-1"))
        val legacyReader = RealBacklogStatusReader(
            dao = dao,
            plStatus = { HarnessPlStatus.Reachable(200) },
            identityStore = legacyStore,
            coordinator = coordinator,
            calendarCapability = { _, _ -> 0 },
            publisher = null,
        )
        assertEquals("0.9.9", legacyReader.read().journalVersion?.version)
        assertEquals(1, legacyStore.loadCount)
    }
}
