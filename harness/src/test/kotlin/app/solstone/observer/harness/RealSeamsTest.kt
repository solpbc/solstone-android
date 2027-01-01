// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.model.QueueState
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalVersionFreshness
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PlHttpClient
import app.solstone.platform.identity.file.JournalDelivery
import app.solstone.platform.persistence.room.EventRow
import app.solstone.platform.persistence.room.ImportLastDelivery
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentDaoWithoutIntake
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SyncStateRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RealSeamsTest {

    @Test
    fun backlogStatusReaderReadsJournalVersionFromCoordinator() {
        val versionStore = TestJournalVersionStore()
        versionStore.save(JournalVersionRecord("inst-1", "fp-1", "0.9.5"))
        val coordinator = JournalVersionRefreshCoordinator(versionStore)
        val identityStore = TestIdentityStore()
        identityStore.save(
            PairedHome(
                instanceId = "inst-1",
                homeLabel = "home",
                relayOrigin = null,
                caChainFingerprint = "fp-1",
                clientCertFingerprint = "fp-client",
                observerHandle = "phone",
                deviceToken = null,
                expiresAt = null,
                state = IdentityState.PAIRED,
            ),
        )

        val reader = RealBacklogStatusReader(
            dao = TestSegmentDao(),
            plStatus = { HarnessPlStatus.Reachable(200) },
            identityStore = identityStore,
            coordinator = coordinator,
        )

        val status = reader.read()
        assertEquals("0.9.5", status.journalVersion?.version)
        assertEquals(JournalVersionFreshness.LAST_KNOWN, status.journalVersion?.freshness)
    }

    @Test
    fun backlogStatusReaderReflectsInvalidationFromPlStatusCall() {
        val versionStore = TestJournalVersionStore()
        versionStore.save(JournalVersionRecord("inst-1", "fp-1", "0.9.5"))
        val coordinator = JournalVersionRefreshCoordinator(versionStore)
        coordinator.onUsableConnection("inst-1", "fp-1") {
            object : PlHttpClient {
                override fun request(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                    maxResponseBytes: Int,
                ): HttpResponse = when (path) {
                    "/app/network/api/clients/self" -> HttpResponse(
                        200,
                        emptyMap(),
                        """{"protocol_version":1,"revision":1,"reported":null,"journal":{"name":"home","version":"0.9.5"},"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray(),
                    )
                    else -> HttpResponse(200, emptyMap(), """{"version":{"current":"0.9.5"}}""".toByteArray())
                }
            }
        }
        Thread.sleep(100)
        assertEquals(JournalVersionFreshness.CURRENT, coordinator.currentReading("inst-1", "fp-1").freshness)

        val identityStore = TestIdentityStore()
        identityStore.save(
            PairedHome(
                instanceId = "inst-1",
                homeLabel = "home",
                relayOrigin = null,
                caChainFingerprint = "fp-1",
                clientCertFingerprint = "fp-client",
                observerHandle = "phone",
                deviceToken = null,
                expiresAt = null,
                state = IdentityState.PAIRED,
            ),
        )

        val reader = RealBacklogStatusReader(
            dao = TestSegmentDao(),
            plStatus = {
                coordinator.onConnectionLost()
                HarnessPlStatus.PairedButUnreachable("connection lost")
            },
            identityStore = identityStore,
            coordinator = coordinator,
        )

        val status = reader.read()
        assertEquals(HarnessPlStatus.PairedButUnreachable("connection lost"), status.plStatus)
        assertEquals("0.9.5", status.journalVersion?.version)
        assertEquals(JournalVersionFreshness.LAST_KNOWN, status.journalVersion?.freshness)
    }

    @Test
    fun evidenceReaderCountsFoldersAndGlowsAndKeepsCapabilityHeldStreamsWakeEligible() {
        val countsByStream = mapOf(
            app.solstone.core.sources.MAIN_STREAM to 0,
            app.solstone.core.sources.WATCH_STREAM to 0,
            app.solstone.core.sources.CALENDAR_STREAM to 2,
            app.solstone.core.sources.OBSIDIAN_STREAM to 3,
            app.solstone.core.sources.SCREENSHOTS_STREAM to 4,
        )
        val dao = object : TestSegmentDao() {
            override fun pendingCount(stream: String, homeInstanceId: String?): Int = countsByStream[stream] ?: 0
        }

        // Folder-only backlog wakes opportunistic sync.
        val folderOnly = RealEvidenceReader(
            dao = TestSegmentDao(),
            pendingFolders = { 2 },
        )
        assertEquals(2, folderOnly.pendingCount())

        // Glow + folders + capability-held streams all stay wake-eligible so a journal upgrade
        // re-probes capabilities on network recovery.
        val wakeReader = RealEvidenceReader(
            dao = dao,
            currentJournalId = { "inst-1" },
            pendingImports = { 1 },
            pendingFolders = { 5 },
            pendingGlows = { 6 },
        )
        assertEquals(2 + 3 + 4 + 1 + 5 + 6, wakeReader.pendingCount())

        // Meanwhile RealBacklogStatusReader uses the shared counter with capability exclusions for UI truth.
        val identityStore = TestIdentityStore().apply {
            save(
                PairedHome(
                    instanceId = "inst-1",
                    homeLabel = "home",
                    relayOrigin = null,
                    caChainFingerprint = "fp-1",
                    clientCertFingerprint = "fp-client",
                    observerHandle = "phone",
                    deviceToken = null,
                    expiresAt = null,
                    state = IdentityState.PAIRED,
                ),
            )
        }
        val uiStatus = RealBacklogStatusReader(
            dao = dao,
            plStatus = { HarnessPlStatus.Reachable(200) },
            identityStore = identityStore,
            calendarCapability = { _, _ -> 0 },
            obsidianCapability = { false },
            screenshotsCapability = { false },
            pendingFolders = { 5 },
            pendingGlows = { 6 },
        ).read()
        assertEquals(5 + 6, uiStatus.pendingCount)
        assertEquals(true, uiStatus.calendarHeldForJournal)
    }

    @Test
    fun backlogStatusReaderForcesNullInstanceAndVersionWhenPublisherSnapshotIsUncertain() {
        val observedInstances = mutableListOf<String?>()
        val dao = object : TestSegmentDao() {
            override fun pendingCount(stream: String, homeInstanceId: String?): Int {
                observedInstances += homeInstanceId
                return 0
            }
        }
        val versionStore = TestJournalVersionStore().apply {
            save(JournalVersionRecord("inst-keyed", "fp-keyed", "0.9.5"))
        }
        val uncertainPublisher = object : app.solstone.core.identity.PairingPublisher {
            override fun currentSnapshot(): app.solstone.core.identity.PairingGraphSnapshot =
                app.solstone.core.identity.PairingGraphSnapshot.Uncertain(
                    sequenceNumber = 1L,
                    reason = app.solstone.core.identity.PersistenceIssue.DURABILITY_UNCERTAIN,
                )
            override fun subscribe(
                observer: (app.solstone.core.identity.PairingGraphSnapshot) -> Unit,
            ): app.solstone.core.identity.SubscriptionHandle = app.solstone.core.identity.SubscriptionHandle {}
            override fun <T> withMutationBoundary(block: () -> T): T = block()
            override fun acquireDirectLease(): app.solstone.core.identity.PairingLease.Direct? = null
            override fun acquireRelayLease(): app.solstone.core.identity.PairingLease.Relay? = null
            override fun validateLease(lease: app.solstone.core.identity.PairingLease): Boolean = false
            override fun installOrReplace(
                home: PairedHome,
                credential: ClientCredential,
                directEndpoint: app.solstone.core.model.DirectEndpoint?,
                isDirectAssociated: Boolean,
                provenance: app.solstone.core.identity.PairingProvenance,
                directEndpoints: List<app.solstone.core.model.DirectEndpoint>,
            ): app.solstone.core.identity.GraphMutationResult = error("unused")
            override fun replaceDirectEndpoints(
                expected: app.solstone.core.identity.PairingGraphSnapshot.Committed,
                endpoints: List<app.solstone.core.model.DirectEndpoint>,
            ): app.solstone.core.identity.GraphMutationResult = error("unused")
            override fun updateRelayAccess(
                expectedPairing: app.solstone.core.identity.PairingGeneration,
                relayOrigin: String,
                deviceToken: String,
                expiresAt: String?,
            ): app.solstone.core.identity.GraphMutationResult = error("unused")
            override fun revokeRelayAccess(
                expectedPairing: app.solstone.core.identity.PairingGeneration,
            ): app.solstone.core.identity.GraphMutationResult = error("unused")
            override fun forget(): app.solstone.core.identity.GraphMutationResult = error("unused")
            override fun associateDirectIfProven(
                expectedPairing: app.solstone.core.identity.PairingGeneration,
                endpoint: app.solstone.core.model.DirectEndpoint,
                proof: () -> Boolean,
            ): Boolean = false
        }

        val status = RealBacklogStatusReader(
            dao = dao,
            plStatus = { HarnessPlStatus.NotPaired },
            coordinator = JournalVersionRefreshCoordinator(versionStore),
            publisher = uncertainPublisher,
            currentJournalId = { "stale-id-must-not-leak" },
            keyedJournal = { "inst-keyed" to "fp-keyed" },
        ).read()

        assertNull(status.journalVersion)
        assertEquals(listOf<String?>(null), observedInstances.distinct())
    }

    @Test
    fun backlogStatusReaderReturnsNullWhenNoIdentityOrCoordinator() {
        val reader = RealBacklogStatusReader(
            dao = TestSegmentDao(),
            plStatus = { HarnessPlStatus.NotPaired },
        )

        val status = reader.read()
        assertNull(status.journalVersion)
        assertEquals(false, status.networkPresent)
    }

    @Test
    fun backlogStatusReaderForwardsPresentedNetworkPresent() {
        val reader = RealBacklogStatusReader(
            dao = TestSegmentDao(),
            plStatus = { HarnessPlStatus.PairedButUnreachable("offline") },
            present = { pending, _ -> PresentedStatus(PresentedConnection.OFFLINE, pending, networkPresent = true) },
        )

        val status = reader.read()
        assertEquals(PresentedConnection.OFFLINE, status.connection)
        assertEquals(true, status.networkPresent)
    }

    @Test
    fun backlogStatusReaderCapabilityOrderingGlowSourceIdAndImportSendingTransferActivity() {
        val identityStore = TestIdentityStore()
        identityStore.save(
            PairedHome(
                instanceId = "inst-cap",
                homeLabel = "home",
                relayOrigin = null,
                caChainFingerprint = "fp-cap",
                clientCertFingerprint = "fp-client",
                observerHandle = "phone",
                deviceToken = null,
                expiresAt = null,
                state = IdentityState.PAIRED,
            ),
        )
        val countsByStream = mapOf(
            app.solstone.core.sources.MAIN_STREAM to 1,
            app.solstone.core.sources.CALENDAR_STREAM to 2,
            app.solstone.core.sources.OBSIDIAN_STREAM to 3,
            app.solstone.core.sources.SCREENSHOTS_STREAM to 4,
        )
        val dao = object : TestSegmentDao() {
            override fun pendingCount(stream: String, homeInstanceId: String?): Int = countsByStream[stream] ?: 0
            override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = when (stream) {
                app.solstone.core.sources.MAIN_STREAM -> listOf("audio")
                else -> listOf(stream)
            }
        }
        val importBacklog = HarnessImportBacklog(
            pendingCount = 1,
            attentionCount = 0,
            pairingIncomplete = false,
            refused = false,
            gate = app.solstone.platform.work.ImportVersionGate.SUPPORTED,
            sending = true,
            lastDelivery = null,
            currentInstanceId = "inst-cap",
        )
        val reader = RealBacklogStatusReader(
            dao = dao,
            plStatus = { HarnessPlStatus.Reachable(200) },
            identityStore = identityStore,
            imports = { importBacklog },
            calendarCapability = { _, _ -> 0 },
            obsidianCapability = { false },
            screenshotsCapability = { false },
            pendingFolders = { 0 },
            pendingGlows = { 2 },
            glowsHeld = { true },
            activelyTransferring = { false },
        )

        val status = reader.read()
        // Calendar capability == 0 keeps calendarHeldForJournal == true while contributing 0 and omitting CALENDAR_STREAM;
        // Obsidian and Screenshots with capability == false also contribute 0 and omit their source IDs;
        // Main (1) + Glow (2) + Imports (1) = 4; importBacklog.sending ORs activelyTransferring to true.
        assertEquals(true, status.calendarHeldForJournal)
        assertEquals(true, status.glowsHeldForJournal)
        assertEquals(4, status.pendingCount)
        assertEquals(setOf("audio", "glow"), status.pendingSourceIds.toSet())
        assertEquals(true, status.activelyTransferring)
    }

    @Test
    fun onlyTheJournalThatLastTookSomethingInHasIt() {
        var paired: String? = "journal-a"
        var record: JournalDelivery? = null
        var imported: ImportLastDelivery? = null
        // Rows that went to some journal before this was kept don't say which one, so they decide nothing.
        val dao = object : TestSegmentDao() {
            override fun segmentsByState(state: QueueState): List<SegmentRow> = error("no segment row is asked")
            override fun hasRefusedSegment(homeInstanceId: String?): Boolean = false
        }
        fun tookIn() = RealBacklogStatusReader(
            dao = dao,
            plStatus = { HarnessPlStatus.Reachable(200) },
            currentJournalId = { paired },
            imports = {
                HarnessImportBacklog(
                    pendingCount = 0,
                    attentionCount = 0,
                    pairingIncomplete = false,
                    refused = false,
                    gate = app.solstone.platform.work.ImportVersionGate.SUPPORTED,
                    sending = false,
                    lastDelivery = imported,
                    currentInstanceId = paired,
                )
            },
            lastDelivery = { record },
        ).read().journalTookIn

        assertEquals(false, tookIn())
        // Someone connected before this was kept: an import already names the journal that took it.
        imported = ImportLastDelivery(at = 10, instanceId = "journal-a")
        assertEquals(true, tookIn())
        record = JournalDelivery("journal-a", 20)
        assertEquals(true, tookIn())

        paired = "journal-b"
        assertEquals(false, tookIn())
        record = JournalDelivery("journal-b", 30)
        assertEquals(true, tookIn())
        // Back again. What went to the other journal isn't in this one, whatever the older import says.
        paired = "journal-a"
        assertEquals(false, tookIn())
        imported = ImportLastDelivery(at = 40, instanceId = "journal-a")
        assertEquals(true, tookIn())
        paired = null
        assertEquals(false, tookIn())
    }

    @Test
    fun whatASourceCantSendYetHoldsStatusBack() {
        fun read(
            instance: String? = "journal-a",
            obsidian: Boolean? = null,
            screenshots: Boolean? = null,
            notes: Boolean = false,
            folders: Boolean = false,
            shotsHold: Boolean = false,
            calHold: Boolean = false,
            glows: Boolean = false,
            folderRefused: Boolean = false,
            shotsRefused: Boolean = false,
            notesRefused: Boolean = false,
            glowsRefused: Boolean = false,
            segmentRefused: Boolean = false,
            waiting: Set<String> = emptySet(),
        ) = RealBacklogStatusReader(
            dao = object : TestSegmentDao() {
                override fun pendingCount(stream: String, homeInstanceId: String?): Int = if (stream in waiting) 1 else 0
                override fun hasRefusedSegment(homeInstanceId: String?): Boolean = segmentRefused && homeInstanceId != null
            },
            plStatus = { HarnessPlStatus.Reachable(200) },
            currentJournalId = { instance },
            obsidianCapability = { obsidian },
            screenshotsCapability = { screenshots },
            obsidianHoldsBack = { notes },
            foldersHoldBack = { folders },
            screenshotsHoldsBack = { shotsHold },
            calendarHoldsBack = { calHold },
            glowsHoldBack = { glows },
            foldersHasRefused = { folderRefused },
            screenshotsHasRefused = { shotsRefused },
            obsidianHasRefused = { notesRefused },
            glowsHasRefused = { glowsRefused },
        ).read()

        val noteStream = setOf(app.solstone.core.sources.OBSIDIAN_STREAM)
        val shots = setOf(app.solstone.core.sources.SCREENSHOTS_STREAM)
        assertEquals(true, read(obsidian = false, waiting = noteStream).holdsBack)
        assertEquals(true, read(screenshots = false, waiting = shots).holdsBack)
        assertEquals(true, read(notes = true).holdsBack)
        assertEquals(true, read(folders = true).holdsBack)
        assertEquals(true, read(shotsHold = true).holdsBack)
        assertEquals(true, read(calHold = true).holdsBack)
        assertEquals(true, read(glows = true).holdsBack)

        for (status in listOf(
            read(folderRefused = true),
            read(shotsRefused = true),
            read(notesRefused = true),
            read(glowsRefused = true),
            read(segmentRefused = true),
        )) {
            assertEquals(true, status.hasRefusedItem)
            assertEquals(false, status.holdsBack)
        }
        assertEquals(false, read(instance = null, segmentRefused = true).hasRefusedItem)

        // Nothing is kept, or what is here is counted as waiting.
        assertEquals(false, read(obsidian = false, screenshots = false).holdsBack)
        assertEquals(false, read().hasRefusedItem)
        for (status in listOf(read(obsidian = true, waiting = noteStream), read(screenshots = null, waiting = shots))) {
            assertEquals(false, status.holdsBack)
            assertEquals(1, status.pendingCount)
        }
    }

    @Test
    fun plStatusProbeReturnsNotPairedWhenEmpty() {
        val endpointStore = TestEndpointStore()
        val credentialStore = TestCredentialStore()
        val identityStore = TestIdentityStore()
        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = identityStore,
        )
        assertEquals(HarnessPlStatus.NotPaired, probe.probe())
    }

    @Test
    fun directConnectExceptionFallsBackToRelayAndSchedulesCoordinatorsWhenLiveEligible() {
        val endpointStore = TestEndpointStore().apply { save(DirectEndpoint("192.0.2.1", 7657)) }
        val credentialStore = TestCredentialStore().apply { save(ClientCredential("priv", "cert", listOf("ca"))) }
        val home = PairedHome(
            instanceId = "home-1",
            homeLabel = "Home",
            relayOrigin = "https://link.solstone.app",
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = "sha256:client",
            observerHandle = "phone",
            deviceToken = "token_abc",
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val identityStore = TestIdentityStore().apply { save(home) }
        val mutator = TestMutator(home, liveEligible = true)
        val journalVersionStore = TestJournalVersionStore()
        val journalCoord = JournalVersionRefreshCoordinator(journalVersionStore)
        val relayCoord = app.solstone.core.pl.RelayAccessRefreshCoordinator(mutator)

        var directOpened = false
        var relayOpened = false
        val journalLatch = java.util.concurrent.CountDownLatch(1)
        val relayLatch = java.util.concurrent.CountDownLatch(1)

        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = identityStore,
            coordinator = journalCoord,
            relayAccessCoordinator = relayCoord,
            mutator = mutator,
            localDescriptionProvider = { app.solstone.core.pl.ClientReportedDescription("Phone", "1.0", "Android") },
            openTransport = { transport, _ ->
                when (transport) {
                    is app.solstone.platform.work.SyncTransport.Direct -> {
                        directOpened = true
                        throw java.net.ConnectException("direct refused")
                    }
                    is app.solstone.platform.work.SyncTransport.Relay -> {
                        relayOpened = true
                        object : PlHttpClient {
                            override fun request(
                                method: String,
                                path: String,
                                headers: Map<String, String>,
                                body: ByteArray?,
                                maxResponseBytes: Int,
                            ): HttpResponse {
                                if (path == "/app/network/api/status") {
                                    return HttpResponse(200, emptyMap(), ByteArray(0))
                                }
                                if (path.startsWith("/app/network/api/clients/self")) {
                                    journalLatch.countDown()
                                    return HttpResponse(200, emptyMap(), """{"protocol_version":1,"revision":1,"reported":null,"journal":{"name":"Home","version":"1.0.0"},"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray())
                                }
                                if (path.startsWith("/app/network/api/relay/access")) {
                                    relayLatch.countDown()
                                    return HttpResponse(200, emptyMap(), """{"protocol_version":1,"status":"not_configured"}""".toByteArray())
                                }
                                return HttpResponse(200, emptyMap(), ByteArray(0))
                            }
                        }
                    }
                }
            },
        )

        val result = probe.probe()
        assertEquals(HarnessPlStatus.Reachable(200), result)
        kotlin.test.assertTrue(directOpened)
        kotlin.test.assertTrue(relayOpened)
        kotlin.test.assertTrue(journalLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        kotlin.test.assertTrue(relayLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun directStatusRemainsReachableAcrossSamePairingRelayMutation() {
        val endpointStore = TestEndpointStore().apply { save(DirectEndpoint("192.0.2.1", 7657)) }
        val credentialStore = TestCredentialStore().apply { save(ClientCredential("priv", "cert", listOf("ca"))) }
        val home = PairedHome(
            instanceId = "home-1",
            homeLabel = "Home",
            relayOrigin = "https://old.example",
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = "sha256:client",
            observerHandle = "phone",
            deviceToken = "old-token",
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val identityStore = TestIdentityStore().apply { save(home) }
        val mutator = TestMutator(home)

        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = identityStore,
            mutator = mutator,
            openTransport = { _, _ ->
                object : PlHttpClient {
                    override fun request(
                        method: String,
                        path: String,
                        headers: Map<String, String>,
                        body: ByteArray?,
                        maxResponseBytes: Int,
                    ): HttpResponse {
                        val access = requireNotNull(mutator.accessSnapshot())
                        mutator.mutate(access.pairing, access.generation) {
                            it.copy(relayOrigin = "https://new.example", deviceToken = "new-token")
                        }
                        return HttpResponse(200, emptyMap(), ByteArray(0))
                    }
                }
            },
        )

        assertEquals(HarnessPlStatus.Reachable(200), probe.probe())
    }

    // Inverted from the old rule, under which any TLS exception at the saved address kept the probe
    // off the relay. That failure is not the journal's verdict, so the relay is still tried in the
    // same check. Falsified by the old classifier.
    @Test
    fun aDirectTlsFailureThatIsNotAVerdictStillReachesTheRelay() {
        val (probe, opened) = probeWith(liveEligible = true) { transport ->
            when (transport) {
                is app.solstone.platform.work.SyncTransport.Direct -> throw javax.net.ssl.SSLPeerUnverifiedException("peer not verified")
                is app.solstone.platform.work.SyncTransport.Relay -> answering(200)
            }
        }
        assertEquals(HarnessPlStatus.Reachable(200), probe.probe())
        kotlin.test.assertTrue(opened.any { it is app.solstone.platform.work.SyncTransport.Relay })
    }

    // The journal's refusal at the saved address decides the check: the relay is not dialled for it.
    // Falsified by trying the relay after a verdict, which would count the refusal twice or hide it.
    @Test
    fun aDirectRefusalDecidesTheCheckAndTheRelayIsNotDialled() {
        val (probe, opened) = probeWith(liveEligible = true) { transport ->
            when (transport) {
                is app.solstone.platform.work.SyncTransport.Direct -> refusing(app.solstone.core.pl.HandshakeFailure.TLS_REFUSED, 80)
                is app.solstone.platform.work.SyncTransport.Relay -> answering(200)
            }
        }
        kotlin.test.assertIs<HarnessPlStatus.PairedButUnreachable>(probe.probe())
        assertEquals(listOf<Any>(app.solstone.platform.work.SyncTransport.Direct(DirectEndpoint("192.0.2.1", 7657))), opened)
    }

    // A different journal at the saved address: the check reaches the relay in the same run and the
    // sighting is recorded with the address it answered at. Falsified by an unknown journal that
    // ends the check, or a sighting lost once the relay answered.
    @Test
    fun aDirectUnknownJournalReachesTheRelayAndRecordsTheSighting() {
        val lines = mutableListOf<String>()
        val (probe, opened) = probeWith(liveEligible = true, dialEvents = app.solstone.core.pl.DialEventLog { lines += it }) { transport ->
            when (transport) {
                is app.solstone.platform.work.SyncTransport.Direct -> throw app.solstone.core.pl.UnknownJournalException("192.0.2.1:7657", "claimed-journal-id")
                is app.solstone.platform.work.SyncTransport.Relay -> answering(200)
            }
        }
        assertEquals(HarnessPlStatus.Reachable(200), probe.probe())
        kotlin.test.assertTrue(opened.any { it is app.solstone.platform.work.SyncTransport.Relay })
        kotlin.test.assertTrue(
            lines.contains("kind=dial host=192.0.2.1 port=7657 outcome=unknown-journal claimed-journal=claimed-journal-id"),
            "$lines",
        )
    }

    private fun probeWith(
        liveEligible: Boolean,
        dialEvents: app.solstone.core.pl.DialEventLog? = null,
        open: (app.solstone.platform.work.SyncTransport) -> PlHttpClient,
    ): Pair<RealPlStatusProbe, List<app.solstone.platform.work.SyncTransport>> {
        val endpointStore = TestEndpointStore().apply { save(DirectEndpoint("192.0.2.1", 7657)) }
        val credentialStore = TestCredentialStore().apply { save(ClientCredential("priv", "cert", listOf("ca"))) }
        val home = PairedHome(
            instanceId = "home-1",
            homeLabel = "Home",
            relayOrigin = "https://link.solstone.app",
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = "sha256:client",
            observerHandle = "phone",
            deviceToken = "token_abc",
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val opened = mutableListOf<app.solstone.platform.work.SyncTransport>()
        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = TestIdentityStore().apply { save(home) },
            mutator = TestMutator(home, liveEligible = liveEligible),
            openTransport = { transport, _ ->
                opened += transport
                open(transport)
            },
            dialEvents = dialEvents,
        )
        return probe to opened
    }

    private fun answering(status: Int) = object : PlHttpClient {
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse =
            HttpResponse(status, emptyMap(), ByteArray(0))
    }

    private fun refusing(failure: app.solstone.core.pl.HandshakeFailure, code: Int) = object : PlHttpClient {
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse =
            throw app.solstone.core.pl.JournalRefusalException(failure, code)
    }

    @Test
    fun directConnectExceptionDoesNotOpenRelayWhenLiveIneligible() {
        val endpointStore = TestEndpointStore().apply { save(DirectEndpoint("192.0.2.1", 7657)) }
        val credentialStore = TestCredentialStore().apply { save(ClientCredential("priv", "cert", listOf("ca"))) }
        val home = PairedHome(
            instanceId = "home-1",
            homeLabel = "Home",
            relayOrigin = "https://link.solstone.app",
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = "sha256:client",
            observerHandle = "phone",
            deviceToken = "token_abc",
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val identityStore = TestIdentityStore().apply { save(home) }
        val mutator = TestMutator(home, liveEligible = false)
        var relayOpened = false

        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = identityStore,
            mutator = mutator,
            openTransport = { transport, _ ->
                when (transport) {
                    is app.solstone.platform.work.SyncTransport.Direct -> {
                        throw java.net.ConnectException("direct refused")
                    }
                    is app.solstone.platform.work.SyncTransport.Relay -> {
                        relayOpened = true
                        object : PlHttpClient {
                            override fun request(
                                method: String,
                                path: String,
                                headers: Map<String, String>,
                                body: ByteArray?,
                                maxResponseBytes: Int,
                            ): HttpResponse = HttpResponse(200, emptyMap(), ByteArray(0))
                        }
                    }
                }
            },
        )

        val result = probe.probe()
        kotlin.test.assertIs<HarnessPlStatus.PairedButUnreachable>(result)
        kotlin.test.assertFalse(relayOpened)
    }

    @Test
    fun opportunisticSyncEmptySpoolInvokesRecoveryProbeAndSchedulesJobs() {
        val endpointStore = TestEndpointStore().apply { save(DirectEndpoint("192.0.2.1", 7657)) }
        val credentialStore = TestCredentialStore().apply { save(ClientCredential("priv", "cert", listOf("ca"))) }
        val home = PairedHome(
            instanceId = "home-1",
            homeLabel = "Home",
            relayOrigin = null,
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = "sha256:client",
            observerHandle = "phone",
            deviceToken = null,
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val identityStore = TestIdentityStore().apply { save(home) }
        val journalVersionStore = TestJournalVersionStore()
        val journalCoord = JournalVersionRefreshCoordinator(journalVersionStore)
        val journalLatch = java.util.concurrent.CountDownLatch(1)

        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = identityStore,
            coordinator = journalCoord,
            openTransport = { _, _ ->
                object : PlHttpClient {
                    override fun request(
                        method: String,
                        path: String,
                        headers: Map<String, String>,
                        body: ByteArray?,
                        maxResponseBytes: Int,
                    ): HttpResponse {
                        if (path == "/app/network/api/status") {
                            return HttpResponse(200, emptyMap(), ByteArray(0))
                        }
                        if (path.startsWith("/app/network/api/clients/self")) {
                            journalLatch.countDown()
                            return HttpResponse(200, emptyMap(), """{"protocol_version":1,"revision":1,"reported":null,"journal":{"name":"Home","version":"1.0.0"},"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray())
                        }
                        return HttpResponse(200, emptyMap(), ByteArray(0))
                    }
                }
            },
        )

        val evidence = FakeEvidenceReader(sync = HarnessSyncState(0, null, null))
        var enqueued = false
        val syncEnqueue = object : SyncEnqueue {
            override fun enqueueNow() {
                enqueued = true
            }
            override fun enqueuePeriodic() {}
        }
        val network = object : NetworkAvailability {
            private var listener: (() -> Unit)? = null
            override fun isUsableNow(): Boolean = true
            override fun start(onUsable: () -> Unit) {
                listener = onUsable
            }
            override fun stop() {
                listener = null
            }
            fun trigger() {
                listener?.invoke()
            }
        }

        val opportunisticSync = OpportunisticSync(
            evidenceReader = evidence,
            syncEnqueue = syncEnqueue,
            networkAvailability = network,
            emptySpoolRecovery = { probe.probe() },
        )

        opportunisticSync.start()
        network.trigger()
        kotlin.test.assertFalse(enqueued)
        kotlin.test.assertTrue(journalLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))

        opportunisticSync.onPairingSuccess()
        kotlin.test.assertTrue(enqueued)
    }

    @Test
    fun failedCheckNamesTheDialedAddressAndLogsEachDialWithoutRelaySecrets() {
        val endpointStore = TestEndpointStore().apply { save(DirectEndpoint("192.0.2.1", 7657)) }
        val credentialStore = TestCredentialStore().apply { save(ClientCredential("priv", "cert", listOf("ca"))) }
        val home = PairedHome(
            instanceId = "instance-7f3a",
            homeLabel = "Home",
            relayOrigin = "https://link.solstone.app",
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = "sha256:client",
            observerHandle = "phone",
            deviceToken = "device-token-9c1e",
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val identityStore = TestIdentityStore().apply { save(home) }
        val lines = mutableListOf<String>()

        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = credentialStore,
            identityStore = identityStore,
            mutator = TestMutator(home, liveEligible = true),
            openTransport = { transport, _ ->
                when (transport) {
                    is app.solstone.platform.work.SyncTransport.Direct -> throw java.net.ConnectException("direct refused")
                    is app.solstone.platform.work.SyncTransport.Relay -> throw java.net.SocketTimeoutException("relay timed out")
                }
            },
            dialEvents = app.solstone.core.pl.DialEventLog { lines += it },
        )

        val result = kotlin.test.assertIs<HarnessPlStatus.PairedButUnreachable>(probe.probe())

        assertEquals("192.0.2.1:7657", result.address)
        assertEquals(
            listOf(
                "kind=dial host=192.0.2.1 port=7657 outcome=failed",
                "kind=dial host=link.solstone.app port=443 outcome=no-answer",
            ),
            lines,
        )
        val relayLine = lines.last()
        kotlin.test.assertTrue(relayLine.contains("host=link.solstone.app"))
        kotlin.test.assertFalse(relayLine.contains("device-token-9c1e"))
        kotlin.test.assertFalse(relayLine.contains("instance-7f3a"))
        kotlin.test.assertFalse(relayLine.contains("/"), "no origin path: $relayLine")
    }

    @Test
    fun checkThatNeverDialedNamesNoAddress() {
        val endpointStore = TestEndpointStore().apply { save(DirectEndpoint("192.0.2.1", 7657)) }
        val home = PairedHome(
            instanceId = "home-1",
            homeLabel = "Home",
            relayOrigin = null,
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = "sha256:client",
            observerHandle = "phone",
            deviceToken = null,
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val lines = mutableListOf<String>()
        var opened = false

        val probe = RealPlStatusProbe(
            endpointStore = endpointStore,
            credentialStore = TestCredentialStore(),
            identityStore = TestIdentityStore().apply { save(home) },
            openTransport = { _, _ ->
                opened = true
                throw java.net.ConnectException("must not dial")
            },
            dialEvents = app.solstone.core.pl.DialEventLog { lines += it },
        )

        assertEquals(HarnessPlStatus.PairedButUnreachable("missing credential"), probe.probe())
        assertNull((probe.probe() as HarnessPlStatus.PairedButUnreachable).address)
        kotlin.test.assertFalse(opened)
        assertEquals(emptyList(), lines)
    }

    @Test
    fun pinMismatchExceptionClassifiesAsNotVerifiedAtItsCandidate() {
        val failure = app.solstone.platform.pl.transport.conscrypt.DirectPairNotVerifiedException(
            "10.0.0.2",
            7657,
            "scanned a pair link whose host did not match its CA pin",
        )

        assertEquals(
            PairAttemptOutcome.NotVerified("10.0.0.2", 7657),
            classifyPairException(failure, "10.0.1.2", 7657, PairRoute.DIRECT) { true },
        )
    }

    @Test
    fun liveJournalBacklogOverridesCachedZeroWithoutLosingTimestamps() {
        val dao = object : TestSegmentDao() {
            override fun syncState() = SyncStateRow(pendingCount = 0, lastSuccessAt = 42L, lastFailureAt = null)
            override fun pendingCount(stream: String, homeInstanceId: String?): Int =
                if (stream == app.solstone.core.sources.MAIN_STREAM && homeInstanceId == "B") 1 else 0
        }
        var journal = "A"
        val reader = RealEvidenceReader(dao, currentJournalId = { journal })
        assertEquals(0, reader.syncState().pendingCount)
        journal = "B"
        assertEquals(1, reader.syncState().pendingCount)
        assertEquals(42L, reader.syncState().lastSuccessAt)
    }

    @Test
    fun realEvidenceReaderPendingCountIncludesWaitingImports() {
        val reader = RealEvidenceReader(
            dao = TestSegmentDao(),
            pendingImports = { 2 },
        )

        assertEquals(2, reader.pendingCount())
        assertEquals(2, reader.syncState().pendingCount)
    }

    private class TestEndpointStore : EndpointStore {
        private var endpoint: DirectEndpoint? = null
        override fun save(endpoint: DirectEndpoint) {
            this.endpoint = endpoint
        }
        override fun load(): DirectEndpoint? = endpoint
        override fun clear() {
            endpoint = null
        }
    }

    private class TestCredentialStore : ClientCredentialStore {
        private var credential: ClientCredential? = null
        override fun save(credential: ClientCredential) {
            this.credential = credential
        }
        override fun load(): ClientCredential? = credential
        override fun clear() {
            credential = null
        }
    }

    private open class TestSegmentDao : SegmentDaoWithoutIntake() {
        override fun insertReceipt(receipt: app.solstone.platform.persistence.room.WatchBundleReceiptRow) = Unit
        override fun receiptByBundleId(bundleId: String): app.solstone.platform.persistence.room.WatchBundleReceiptRow? = null
        override fun insertSegment(segment: SegmentRow) = Unit
        override fun insertFiles(files: List<SegmentFileRow>) = Unit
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
        override fun pendingCount(stream: String, homeInstanceId: String?): Int = 0
        override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
        override fun segmentState(id: String): QueueState? = null
        override fun updateState(id: String, state: QueueState): Int = 0
        override fun deleteFilesBySegmentId(segmentId: String): Int = 0
    }

    private class TestJournalVersionStore : JournalVersionStore {
        private var record: JournalVersionRecord? = null
        override fun save(record: JournalVersionRecord) {
            this.record = record
        }
        override fun load(): JournalVersionRecord? = record
        override fun clear() {
            record = null
        }
    }

    private class TestIdentityStore : IdentityStore {
        private var home: PairedHome? = null
        override fun save(home: PairedHome) {
            this.home = home
        }
        override fun load(): PairedHome? = home
        override fun clear() {
            home = null
        }
    }

    private class TestMutator(
        private var home: PairedHome?,
        private var liveEligible: Boolean = true,
    ) : app.solstone.core.identity.IdentityMutator {
        override fun current(): PairedHome? = home
        override fun currentPairingGeneration(): app.solstone.core.identity.PairingGeneration? =
            home?.let { app.solstone.core.identity.PairingGeneration(it.instanceId, it.clientCertFingerprint) }
        override fun currentAccessMutationGen(): Long = 0
        override fun isRelayLiveEligible(): Boolean = liveEligible
        override fun disableRelayLive() {
            liveEligible = false
        }
        override fun lastPersistenceIssue(): app.solstone.core.identity.PersistenceIssue? = null
        override fun installNewPairing(home: PairedHome): Boolean = true
        override fun mutate(
            expectedPairing: app.solstone.core.identity.PairingGeneration,
            expectedAccessMutationGen: Long,
            transform: (PairedHome) -> PairedHome,
        ): app.solstone.core.identity.AccessMutationResult {
            val h = home ?: return app.solstone.core.identity.AccessMutationResult.Conflict("missing")
            val next = transform(h)
            home = next
            return app.solstone.core.identity.AccessMutationResult.Applied(next, 1)
        }
    }
}
