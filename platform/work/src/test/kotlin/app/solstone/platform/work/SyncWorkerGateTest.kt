// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.JournalConfirmation
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PushKeyAccess
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.observer.INGEST_PATH
import app.solstone.core.observer.SEGMENTS_PATH
import app.solstone.core.pl.ClientReportedDescription
import app.solstone.core.observer.GlowDelivery
import app.solstone.core.observer.GlowCapture
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.revokeClient
import app.solstone.core.push.DistributorPort
import app.solstone.core.push.DistributorResolution
import app.solstone.core.push.PushRegistrationCoordinator
import app.solstone.core.push.PushRegistrationFile
import app.solstone.core.push.PushRegistrationState
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.wireKeys
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.spool.serializeManifest
import app.solstone.platform.identity.file.FileClientCredentialStore
import app.solstone.platform.identity.file.FileEndpointStore
import app.solstone.platform.identity.file.FileIdentityStore
import app.solstone.platform.identity.file.FileJournalConfirmationStore
import app.solstone.platform.identity.file.FileJournalDeliveryStore
import app.solstone.platform.identity.file.FileJournalMarkStore
import app.solstone.platform.identity.file.FileJournalVersionStore
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.JournalDelivery
import app.solstone.platform.identity.file.SecretProtector
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.EventRow
import app.solstone.platform.persistence.room.FailedSegmentRetirer
import app.solstone.platform.persistence.room.FailedSegmentRetirementResult
import app.solstone.platform.persistence.room.ImportChange
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.ImportDao
import app.solstone.platform.persistence.room.ImportDeliveryRow
import app.solstone.platform.persistence.room.ImportItemRow
import app.solstone.platform.persistence.room.ImportRecentReceiptRow
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SourceIntakeRow
import app.solstone.platform.persistence.room.SyncStateRow
import app.solstone.platform.pl.transport.conscrypt.HttpsPoster
import app.solstone.platform.pl.transport.conscrypt.RelayWebSocketClosedException
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.browser.BrowserHttpResponse
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncWorkerGateTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val fakeProtector = object : SecretProtector {
        override fun protect(plaintext: ByteArray) = plaintext
        override fun unprotect(wrapped: ByteArray) = wrapped
    }

    private val capturedDiag = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        workerLog = { _, _, _ -> }
        JournalConfirmationPolicy.consults = true
        JournalConfirmationGrandfather.resetForTest()
        check(SyncDrainGate.tryAcquire()) { "gate was not free" }
        SyncDrainGate.release()
        capturedDiag.clear()
        SyncWorker.syncDiag = { line -> capturedDiag.add(line) }
    }

    @After
    fun tearDown() {
        SyncWorker.syncDiag = null
        workerLog = { _, _, _ -> }
        JournalConfirmationPolicy.consults = true
        JournalConfirmationGrandfather.resetForTest()
        check(SyncDrainGate.tryAcquire()) { "gate was not free" }
        SyncDrainGate.release()
    }

    private fun testHome(cert: String = "sha256:cert-1", id: String = "home-1") = PairedHome(
        instanceId = id,
        homeLabel = "Home",
        relayOrigin = "https://link.solstone.app",
        caChainFingerprint = "sha256:ca-1",
        clientCertFingerprint = cert,
        observerHandle = "obs",
        deviceToken = "token-1",
        expiresAt = "2030-01-01T00:00:00Z",
        state = IdentityState.PAIRED,
    )

    private fun testCred() = ClientCredential(
        privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey-1\n-----END PRIVATE KEY-----\n",
        clientCertPem = "-----BEGIN CERTIFICATE-----\ncert-1\n-----END CERTIFICATE-----\n",
        caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca-1\n-----END CERTIFICATE-----\n"),
    )

    private class TestDistributorPort : DistributorPort {
        val registeredVapidKeys = CopyOnWriteArrayList<String>()
        override fun resolveDefault(): DistributorResolution = DistributorResolution.Found("org.fake.distributor")
        override fun available(): List<String> = listOf("org.fake.distributor")
        override val ownPackage: String = "app.solstone.phone"
        override fun save(pkg: String) {}
        override fun register(vapidKey: String) {
            registeredVapidKeys.add(vapidKey)
        }
        override fun unregister() {}
        override fun installedSince(pkg: String): Long? = null
    }

    private fun createStores(
        cert: String = "sha256:cert-1",
        enablePush: Boolean = true,
    ): Triple<SyncStores, FilePairingGraph, TestDistributorPort?> {
        val root = temp.newFolder()
        val identFile = File(root, "identity.tsv")
        val credFile = File(root, "credential.pem")
        val epFile = File(root, "endpoint.txt")
        val commitFile = File(root, "pairing.commit")
        val confirmFile = File(root, "journal_confirmation.json")
        val jvFile = File(root, "journal_version.tsv")
        val jmFile = File(root, "journal_mark.json")
        val pushKeyFile = File(root, "push-key.bin")

        val graph = FilePairingGraph(
            identityFile = identFile,
            credentialFile = credFile,
            endpointFile = epFile,
            commitMarkerFile = commitFile,
            protector = fakeProtector,
            pushKeyFile = pushKeyFile,
            pushKeyProtector = fakeProtector,
        )
        val mutator = PublisherIdentityMutatorAdapter(graph)
        val jvStore = FileJournalVersionStore(jvFile)
        val jmStore = FileJournalMarkStore(jmFile)
        val confirmStore = FileJournalConfirmationStore(confirmFile)

        var port: TestDistributorPort? = null
        var pushCoord: PushRegistrationCoordinator? = null
        if (enablePush) {
            val pushDir = File(root, "push").apply { mkdirs() }
            PushRegistrationFile.write(File(pushDir, PushRegistrationFile.FILE_NAME), PushRegistrationState(ownerOn = true)) {}
            val p = TestDistributorPort()
            port = p
            pushCoord = PushRegistrationCoordinator(
                directory = pushDir,
                port = p,
                enabled = true,
                pushKeys = graph,
                pairingNow = { mutator.currentPairingGeneration() },
                log = {},
                enqueue = {},
            )
        }

        val stores = SyncStores(
            publisher = graph,
            pushKeys = graph,
            endpointStore = FileEndpointStore(epFile),
            credentialStore = FileClientCredentialStore(credFile, fakeProtector),
            identityStore = FileIdentityStore(identFile, fakeProtector),
            identityMutator = mutator,
            journalVersionStore = jvStore,
            journalVersionCoordinator = JournalVersionRefreshCoordinator(jvStore),
            relayAccessCoordinator = RelayAccessRefreshCoordinator(mutator),
            journalMarkStore = jmStore,
            journalIdentityCoordinator = JournalIdentityRefreshCoordinator(store = jmStore, publisher = graph),
            journalConfirmationStore = confirmStore,
            pushRegistration = pushCoord,
        )
        return Triple(stores, graph, port)
    }

    private fun setupSpoolAndDrainStore(spoolDir: File): Pair<FakeDrainStore, List<String>> {
        val segmentId1 = "$WORK_TEST_DAY/$MAIN_STREAM/seg-1"
        val segmentDir1 = File(File(File(spoolDir, WORK_TEST_DAY), MAIN_STREAM), "seg-1").apply { mkdirs() }
        File(segmentDir1, "a.bin").writeBytes(byteArrayOf(1, 2, 3))
        val manifest1 = """
            solstone-bundle-manifest-v1
            day=$WORK_TEST_DAY
            segment=seg-1
            startEpochMs=1
            endEpochMs=2
            zoneId=UTC
            utcOffsetSeconds=0
            [files]
            source1	a.bin	sha-a	3	application/octet-stream	1	2
            [gaps]
        """.trimIndent()
        File(segmentDir1, "manifest").writeText(manifest1)

        val day2 = "2026-03-02"
        val segmentId2 = "$day2/$MAIN_STREAM/seg-2"
        val segmentDir2 = File(File(File(spoolDir, day2), MAIN_STREAM), "seg-2").apply { mkdirs() }
        File(segmentDir2, "b.bin").writeBytes(byteArrayOf(4, 5, 6))
        val manifest2 = """
            solstone-bundle-manifest-v1
            day=$day2
            segment=seg-2
            startEpochMs=10
            endEpochMs=20
            zoneId=UTC
            utcOffsetSeconds=0
            [files]
            source2	b.bin	sha-b	3	application/octet-stream	10	20
            [gaps]
        """.trimIndent()
        File(segmentDir2, "manifest").writeText(manifest2)

        val segRow1 = segment(segmentId1).copy(day = WORK_TEST_DAY, stream = MAIN_STREAM, segment = "seg-1", dirSegment = "seg-1", byteSize = 3)
        val fileRow1 = file(segmentId1).copy(sourceId = "source1", name = "a.bin", sha256 = "sha-a", byteSize = 3)
        val segRow2 = segment(segmentId2).copy(day = day2, stream = MAIN_STREAM, segment = "seg-2", dirSegment = "seg-2", byteSize = 3)
        val fileRow2 = file(segmentId2).copy(sourceId = "source2", name = "b.bin", sha256 = "sha-b", byteSize = 3)

        val store = FakeDrainStore(
            segRow1, segRow2,
            files = mapOf(
                segmentId1 to listOf(fileRow1),
                segmentId2 to listOf(fileRow2),
            ),
        )
        return store to listOf(segmentId1, segmentId2)
    }

    private class MockPlHttpClient(
        private val onRequest: (method: String, path: String, body: ByteArray?) -> HttpResponse = { _, _, _ -> HttpResponse(200, emptyMap(), ByteArray(0)) },
    ) : PlHttpClient, Closeable {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            requests.add(RecordedRequest(method, path, headers, body))
            return onRequest(method, path, body)
        }
        override fun close() {}
    }

    private fun standardMockResponses(
        method: String,
        path: String,
        body: ByteArray? = null,
        onPutSelf: (() -> Unit)? = null,
    ): HttpResponse =
        when {
            method == "GET" && path == "/app/network/api/status" ->
                HttpResponse(200, emptyMap(), ByteArray(0))
            method == "GET" && path == "/api/system/status" ->
                HttpResponse(200, emptyMap(), """{"capabilities":[]}""".toByteArray())
            method == "GET" && path == "/app/network/api/clients/self" -> {
                val getJson = """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"1.2.3"},"reported":{"name":"Old Name","platform":null,"device_type":null,"app_id":null,"app_version":null},"owner_label":null,"display_label":"Phone","updated_at":null}"""
                HttpResponse(200, emptyMap(), getJson.toByteArray())
            }
            method == "PUT" && path == "/app/network/api/clients/self" -> {
                onPutSelf?.invoke()
                val putJson = """{"protocol_version":1,"revision":2,"reported":{"name":"android","platform":null,"device_type":null,"app_id":null,"app_version":null},"owner_label":null,"display_label":"Phone","updated_at":null,"journal":{"name":"Home Journal","version":"1.2.3"}}"""
                HttpResponse(200, emptyMap(), putJson.toByteArray())
            }
            method == "GET" && path.startsWith(SEGMENTS_PATH) ->
                HttpResponse(200, emptyMap(), """{"items":[{"key":"remote","observed":true,"files":[]}],"total":1,"protocol_version":3}""".toByteArray())
            method == "POST" && path == INGEST_PATH -> {
                val bodyText = body?.toString(Charsets.UTF_8) ?: ""
                val name = if (bodyText.contains("b.bin")) "b.bin" else "a.bin"
                val sha = if (bodyText.contains("b.bin")) "sha-b" else "sha-a"
                HttpResponse(200, emptyMap(), """{"status":"ok","segment":"srv-a","file_descriptors":[{"submitted":"$name","written":"$name","size":3,"sha256":"$sha","disposition":"written"}]}""".toByteArray())
            }
            method == "GET" && path == "/api/push/vapid-key" -> {
                val pubKeyBytes = ByteArray(65).apply { this[0] = 4 }
                val b64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(pubKeyBytes)
                HttpResponse(200, emptyMap(), """{"public_key":"$b64"}""".toByteArray())
            }
            method == "POST" && path == "/api/push/subscriptions" ->
                HttpResponse(200, emptyMap(), """{"status":"ok"}""".toByteArray())
            method == "POST" && path == "/api/push/register" ->
                HttpResponse(200, emptyMap(), """{"status":"ok"}""".toByteArray())
            method == "GET" && path == "/app/network/api/version" ->
                HttpResponse(200, emptyMap(), """{"journal_name":"Test","protocol_version":1,"revision":1,"reported":null,"owner_label":null,"display_label":"Phone","updated_at":null,"journal":{"name":"J","version":"1.0.0"}}""".toByteArray())
            else ->
                HttpResponse(200, emptyMap(), ByteArray(0))
        }

    @Test
    fun retirementWaitsForTheDrainAndRechecksAuthority() {
        val stores = createStores(enablePush = false).first
        val root = temp.newFolder().toPath()
        val id = "20261213/$MAIN_STREAM/seg-real"
        val dir = Files.createDirectories(root.resolve(id))
        val payload = Files.write(dir.resolve("audio.m4a"), "bytes".toByteArray())
        val original = SegmentRow(
            id = id, day = "20261213", stream = MAIN_STREAM, segment = "seg-real", dirSegment = "seg-real",
            state = QueueState.FAILED, byteSize = 5, sealedAt = 100L, homeInstanceId = "A",
            observerHandle = null, lastStatusCode = 422, lastError = "hard failure",
        )
        val dao = object : DummySegmentDao() {
            var row = original
            override fun segmentById(id: String) = row.takeIf { it.id == id }
            override fun insertSegment(segment: SegmentRow) { row = segment }
        }
        val retirer = FailedSegmentRetirer(root, dao)
        val busy = FailedSegmentRetirementResult.InFlight
        assertTrue(SyncDrainGate.tryAcquire())
        try {
            assertEquals(busy, stores.retireFailedSegment(id, retirer) { error("gate busy") })
        } finally {
            SyncDrainGate.release()
        }
        assertEquals(busy, stores.retireFailedSegment(id, retirer) { SegmentDestination(null, false) })
        assertEquals(busy, stores.retireFailedSegment(id, retirer) { SegmentDestination("B", true) })
        assertEquals(original, dao.row)
        assertEquals("bytes", Files.readAllBytes(payload).decodeToString())
        assertEquals(
            FailedSegmentRetirementResult.Retired,
            stores.retireFailedSegment(id, retirer) { SegmentDestination("A", true) },
        )
        assertEquals(QueueState.EVICTED, dao.row.state)
        assertFalse(Files.exists(dir))
        assertFalse(SyncDrainGate.inUse())
    }

    @Test
    fun gateBusyReturnsRetryWithoutSendClaim() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)

        assertTrue(SyncDrainGate.tryAcquire())
        try {
            val outcome = completeSyncRun(
                openStores = { stores },
                spoolDir = spoolDir,
                drainStore = drainStore,
                openClient = { _, _ -> MockPlHttpClient() },
                localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
            )
            assertEquals(SyncOutcome.RETRY, outcome)
            assertEquals(listOf("kind=sync outcome=retry"), capturedDiag)
            for (segId in segmentIds) {
                assertEquals(QueueState.SEALED, drainStore.row(segId).state)
            }
        } finally {
            SyncDrainGate.release()
        }
    }

    @Test
    fun scenario3_afterCredentialsFrozenSnapshotPreserved() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)

        val client = MockPlHttpClient { method, path, body -> standardMockResponses(method, path, body) }

        val outcome = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> client },
            afterCredentialsFrozen = {
                // Confirm pairing after snapshot was already frozen as unconfirmed
                confirmCurrentJournal(graph, stores.journalConfirmationStore, "sha256:cert-1")
            },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        // Snapshot saw unconfirmed before afterCredentialsFrozen
        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertEquals(listOf("kind=sync outcome=success held=unconfirmed"), capturedDiag)
        for (segId in segmentIds) {
            assertEquals(QueueState.SEALED, drainStore.row(segId).state)
        }
        assertFalse(client.requests.any { it.path == INGEST_PATH })
        assertFalse(client.requests.any { it.path == "/api/push/register" })
    }

    @Test
    fun scenario4_pushDisabledSendsSegmentsWithoutPushRegister() {
        val (stores, graph, port) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)
        confirmCurrentJournal(graph, stores.journalConfirmationStore, "sha256:cert-1")

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)

        val client = MockPlHttpClient { method, path, body -> standardMockResponses(method, path, body) }

        val outcome = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> client },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertEquals(listOf("kind=sync outcome=success"), capturedDiag)
        for (segId in segmentIds) {
            assertEquals(QueueState.EVICTED, drainStore.row(segId).state)
        }
        assertTrue(port == null || port.registeredVapidKeys.isEmpty())
        assertFalse(client.requests.any { it.path == "/api/push/register" })
        assertFalse(client.requests.any { it.path == "/api/push/vapid-key" })
    }

    @Test
    fun aRunRecordsTheJournalThatTookSomethingInAndNothingElseDoes() {
        val (base, graph, _) = createStores(enablePush = false)
        val file = File(temp.newFolder(), "journal_delivery.json")
        val stores = base.copy(journalDeliveryStore = FileJournalDeliveryStore(file))
        fun pair(cert: String, id: String) {
            graph.installOrReplace(testHome(cert, id), testCred(), DirectEndpoint("10.0.0.1", 7657), true)
            confirmCurrentJournal(graph, stores.journalConfirmationStore, cert)
        }
        fun run(at: Long, ingest: HttpResponse? = null) {
            val spoolDir = temp.newFolder()
            val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)
            completeSyncRun(
                openStores = { stores },
                spoolDir = spoolDir,
                drainStore = drainStore,
                openClient = { _, _ ->
                    MockPlHttpClient { method, path, body ->
                        ingest?.takeIf { method == "POST" && path == INGEST_PATH } ?: standardMockResponses(method, path, body)
                    }
                },
                localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
                now = { at },
            )
            segmentIds.forEach { assertEquals(QueueState.EVICTED, drainStore.row(it).state) }
        }
        pair("sha256:cert-1", "home-1")
        // The rows end up done, but the journal was removing those segments and took nothing in.
        run(1_000L, HttpResponse(500, emptyMap(), """{"status":"error","reason_code":"segment_removed"}""".toByteArray()))
        assertNull(stores.journalDeliveryStore?.last())
        run(2_000L)
        assertEquals(JournalDelivery("home-1", 2_000L), FileJournalDeliveryStore(file).last())
        pair("sha256:cert-2", "home-2")
        run(3_000L)
        assertEquals(JournalDelivery("home-2", 3_000L), FileJournalDeliveryStore(file).last())
    }

    @Test
    fun aRecordThatCantBeWrittenLeavesTheDeliveryAsItIs() {
        val (base, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)
        confirmCurrentJournal(graph, base.journalConfirmationStore, "sha256:cert-1")
        val stores = base.copy(
            journalDeliveryStore = FileJournalDeliveryStore(File(temp.newFolder(), "journal_delivery.json")) { _, _ ->
                throw IOException("no space left")
            },
        )
        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)
        val client = MockPlHttpClient { method, path, body -> standardMockResponses(method, path, body) }
        fun run() = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> client },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )
        assertEquals(SyncOutcome.SUCCESS, run())
        segmentIds.forEach { assertEquals(QueueState.EVICTED, drainStore.row(it).state) }
        assertEquals(SyncOutcome.SUCCESS, run())
        assertEquals(segmentIds.size, client.requests.count { it.method == "POST" && it.path == INGEST_PATH }, "each goes once")
        assertNull(stores.journalDeliveryStore?.last())
    }

    @Test
    fun retryReconcilesAnUploadWhoseAcknowledgmentTimedOutAndDeliversTheRest() {
        val (stores, graph, _) = createStores(enablePush = false)
        val endpoints = listOf(DirectEndpoint("10.0.0.1", 7657), DirectEndpoint("10.0.0.2", 7657))
        graph.installOrReplace(testHome(), testCred(), endpoints.first(), true, directEndpoints = endpoints)
        confirmCurrentJournal(graph, stores.journalConfirmationStore, "sha256:cert-1")

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)
        val firstId = segmentIds.first()
        val secondId = segmentIds.last()
        val firstBytes = byteArrayOf(1, 2, 3)
        val firstDigest = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81"
        drainStore.add(
            drainStore.row(firstId).copy(sealedAt = 0),
            drainStore.filesBySegmentId(firstId).map { it.copy(sha256 = firstDigest) },
        )

        fun run(client: MockPlHttpClient) = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> client },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        var journalHasFirst = false
        val stalled = MockPlHttpClient { method, path, body ->
            when {
                journalHasFirst -> throw SocketTimeoutException("test transport timeout")
                method == "POST" && path == INGEST_PATH -> {
                    assertTrue(body!!.decodeToString().contains("a.bin"))
                    assertTrue(body.asList().windowed(firstBytes.size).contains(firstBytes.toList()))
                    journalHasFirst = true
                    throw SocketTimeoutException("test lost acknowledgment")
                }
                else -> standardMockResponses(method, path, body)
            }
        }
        assertEquals(SyncOutcome.RETRY, run(stalled))
        assertTrue(journalHasFirst)
        assertEquals(1, stalled.requests.count { it.method == "POST" && it.path == INGEST_PATH })
        assertEquals(QueueState.FAILED, drainStore.row(firstId).state)
        assertEquals(QueueState.SEALED, drainStore.row(secondId).state)
        assertContentEquals(firstBytes, File(spoolDir, "$firstId/a.bin").readBytes())

        // Advance past the retry delay without sleeping. The journal proves the first copy by its
        // segment key, filename, size and hash, so only the second item needs to go over the wire.
        drainStore.add(drainStore.row(firstId).copy(lastAttemptAt = 0))
        val recovered = MockPlHttpClient { method, path, body ->
            if (method == "GET" && path == "$SEGMENTS_PATH/$WORK_TEST_DAY?source=source1") {
                val inventory = """{"items":[{"key":"seg-1","files":[{"name":"a.bin","size":3,"sha256":"$firstDigest","status":"present"}]}],"total":1,"protocol_version":3}"""
                HttpResponse(200, emptyMap(), inventory.toByteArray())
            } else {
                standardMockResponses(method, path, body)
            }
        }
        assertEquals(SyncOutcome.SUCCESS, run(recovered))
        val delivered = recovered.requests.single { it.method == "POST" && it.path == INGEST_PATH }
        assertTrue(delivered.body!!.decodeToString().contains("b.bin"))
        for (id in segmentIds) assertEquals(QueueState.EVICTED, drainStore.row(id).state)
    }

    @Test
    fun scenario5_unprovenWhileHeldReturnsRetryOrFailureWithoutHeldDiag() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)

        // Status not 200 (503) while held -> returns RETRY
        val failingClient = MockPlHttpClient { _, _, _ -> HttpResponse(503, emptyMap(), ByteArray(0)) }

        val outcomeRetry = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> failingClient },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        assertEquals(SyncOutcome.RETRY, outcomeRetry)
        assertEquals(listOf("kind=sync outcome=retry"), capturedDiag)
        for (segId in segmentIds) {
            assertEquals(QueueState.SEALED, drainStore.row(segId).state)
        }

        capturedDiag.clear()

        // Opener throws non-availability fatal error while held -> returns FAILURE
        val outcomeFailure = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> throw IllegalStateException("fatal opener failure") },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        assertEquals(SyncOutcome.FAILURE, outcomeFailure)
        assertEquals(listOf("kind=sync outcome=failure"), capturedDiag)
        for (segId in segmentIds) {
            assertEquals(QueueState.SEALED, drainStore.row(segId).state)
        }
    }

    @Test
    fun scenario6_legacyGrandfatheredVerbatimFingerprintSends() {
        val cert = "SHA256:UPPERCASE_CERT_123"
        val (stores, graph, _) = createStores(cert = cert, enablePush = false)
        graph.installOrReplace(testHome(cert = cert), testCred(), DirectEndpoint("10.0.0.1", 7657), true)

        JournalConfirmationGrandfather.grandfather(stores.publisher, stores.journalConfirmationStore)

        val inspect = stores.journalConfirmationStore.inspect()
        assertTrue(inspect is StoreInspectResult.Ready)
        assertEquals(cert, inspect.value.confirmed)

        val recovered = recoverSyncCredentials(stores.publisher)
        assertTrue(recovered is SyncCredentials.Ready)
        assertEquals(cert, recovered.identity.clientCertFingerprint)

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)

        val client = MockPlHttpClient { method, path, body -> standardMockResponses(method, path, body) }

        val outcome = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> client },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertEquals(listOf("kind=sync outcome=success"), capturedDiag)
        for (segId in segmentIds) {
            assertEquals(QueueState.EVICTED, drainStore.row(segId).state)
        }
    }

    @Test
    fun scenario7_upgradedPhoneGrandfatherSendsSegments() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)

        // Upgrade scenario: grandfather runs before sync
        JournalConfirmationGrandfather.grandfather(stores.publisher, stores.journalConfirmationStore)

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)

        val client = MockPlHttpClient { method, path, body -> standardMockResponses(method, path, body) }

        val outcome = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> client },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertEquals(listOf("kind=sync outcome=success"), capturedDiag)
        for (segId in segmentIds) {
            assertEquals(QueueState.EVICTED, drainStore.row(segId).state)
        }
    }

    @Test
    fun scenario9_afterGrandfatherTestHookCommitsBSyncSendsNothing() {
        val (stores, graph, _) = createStores(cert = "sha256:cert-a", enablePush = false)
        graph.installOrReplace(testHome(cert = "sha256:cert-a", id = "home-A"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)

        JournalConfirmationGrandfather.grandfather(stores.publisher, stores.journalConfirmationStore)
        val inspectA = stores.journalConfirmationStore.inspect()
        assertTrue(inspectA is StoreInspectResult.Ready)
        assertEquals("sha256:cert-a", inspectA.value.confirmed)

        // Now install new pairing B without confirming B
        graph.installOrReplace(testHome(cert = "sha256:cert-b", id = "home-B"), testCred(), DirectEndpoint("10.0.0.2", 7657), true)

        val spoolDir = temp.newFolder()
        val (drainStore, segmentIds) = setupSpoolAndDrainStore(spoolDir)

        val client = MockPlHttpClient { method, path, body -> standardMockResponses(method, path, body) }

        val outcome = completeSyncRun(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> client },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
        )

        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertEquals(listOf("kind=sync outcome=success held=unconfirmed"), capturedDiag)
        for (segId in segmentIds) {
            assertEquals(QueueState.SEALED, drainStore.row(segId).state)
        }
        assertFalse(client.requests.any { it.path == INGEST_PATH })
    }

    @Test
    fun importOnlyRetrySchedulesShortDelayedRetryAndMarksScheduled() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)
        confirmCurrentJournal(graph, stores.journalConfirmationStore, "sha256:cert-1")
        stores.journalVersionStore.save(JournalVersionRecord("home-1", "sha256:ca-1", "2.0.99"))

        val importRoot = temp.newFolder().toPath()
        val importDao = InMemoryImportDao()
        var nowMs = 1_000_000L
        val importStore = ImportCustodyStore(root = importRoot, dao = importDao, clock = { nowMs })
        val id = importStore.begin("file")!!
        val bytes = "import-body".toByteArray()
        Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), bytes)
        assertTrue(importStore.publish(id, "doc.txt", "text/plain", bytes.size.toLong()))

        val scheduled = mutableListOf<Pair<Long, Boolean>>()
        val busyClient = MockPlHttpClient { method, path, body ->
            when {
                method == "POST" && path == "/app/import/api/save" ->
                    HttpResponse(503, emptyMap(), """{"error":"busy"}""".toByteArray())
                path == "/app/network/api/clients/self" ->
                    HttpResponse(200, emptyMap(), """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"2.0.99"},"reported":{"name":"Phone","platform":null,"device_type":null,"app_id":null,"app_version":null},"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray())
                else -> standardMockResponses(method, path, body)
            }
        }

        // Attempt 1: 15s backoff, importRetryScheduled=true, diagnostic still records retry.
        val first = completeSyncRunDetailed(
            openStores = { stores },
            spoolDir = temp.newFolder(),
            drainStore = FakeDrainStore(),
            openClient = { _, _ -> busyClient },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
            customImportStore = importStore,
            now = { nowMs },
            scheduleImportRetry = { delayMs, allowAppend ->
                scheduled += delayMs to allowAppend
                true
            },
        )
        assertEquals(SyncOutcome.RETRY, first.outcome)
        assertTrue(first.importRetryScheduled)
        assertEquals(listOf(15_000L to true), scheduled)
        assertTrue(capturedDiag.contains("kind=sync outcome=retry"))
        assertTrue(capturedDiag.any { it.contains("kind=import id=$id step=save outcome=retry cause=http-503") })

        // Attempt 2 at now + 15s: 30s backoff.
        nowMs += 15_000L
        val second = completeSyncRunDetailed(
            openStores = { stores },
            spoolDir = temp.newFolder(),
            drainStore = FakeDrainStore(),
            openClient = { _, _ -> busyClient },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
            customImportStore = importStore,
            now = { nowMs },
            scheduleImportRetry = { delayMs, allowAppend ->
                scheduled += delayMs to allowAppend
                true
            },
        )
        assertEquals(SyncOutcome.RETRY, second.outcome)
        assertTrue(second.importRetryScheduled)
        assertEquals(listOf(15_000L to true, 30_000L to true), scheduled)

        // Auth stop on attempt 3 schedules nothing and returns FAILURE.
        nowMs += 30_000L
        val authClient = MockPlHttpClient { method, path, body ->
            when {
                method == "POST" && path == "/app/import/api/save" ->
                    HttpResponse(401, emptyMap(), """{"error":"unauthorized"}""".toByteArray())
                path == "/app/network/api/clients/self" ->
                    HttpResponse(200, emptyMap(), """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"2.0.99"},"reported":{"name":"Phone","platform":null,"device_type":null,"app_id":null,"app_version":null},"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray())
                else -> standardMockResponses(method, path, body)
            }
        }
        val third = completeSyncRunDetailed(
            openStores = { stores },
            spoolDir = temp.newFolder(),
            drainStore = FakeDrainStore(),
            openClient = { _, _ -> authClient },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
            customImportStore = importStore,
            now = { nowMs },
            scheduleImportRetry = { delayMs, allowAppend ->
                scheduled += delayMs to allowAppend
                true
            },
        )
        assertEquals(SyncOutcome.FAILURE, third.outcome)
        assertFalse(third.importRetryScheduled)
        assertEquals(2, scheduled.size)
    }

    @Test
    fun mixedSegmentAndImportRetryKeepsWorkerRetryAndDisallowsAppend() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)
        confirmCurrentJournal(graph, stores.journalConfirmationStore, "sha256:cert-1")
        stores.journalVersionStore.save(JournalVersionRecord("home-1", "sha256:ca-1", "2.0.99"))

        val spoolDir = temp.newFolder()
        val (drainStore, _) = setupSpoolAndDrainStore(spoolDir)

        val importRoot = temp.newFolder().toPath()
        val importDao = InMemoryImportDao()
        val nowMs = 2_000_000L
        val importStore = ImportCustodyStore(root = importRoot, dao = importDao, clock = { nowMs })
        val id = importStore.begin("file")!!
        val bytes = "mixed-body".toByteArray()
        Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), bytes)
        assertTrue(importStore.publish(id, "doc.txt", "text/plain", bytes.size.toLong()))

        val scheduled = mutableListOf<Pair<Long, Boolean>>()
        val busyClient = MockPlHttpClient { method, path, body ->
            when {
                (method == "POST" && path == "/app/import/api/save") || (method == "POST" && path == INGEST_PATH) ->
                    HttpResponse(503, emptyMap(), """{"error":"busy"}""".toByteArray())
                path == "/app/network/api/clients/self" ->
                    HttpResponse(200, emptyMap(), """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"2.0.99"},"reported":{"name":"Phone","platform":null,"device_type":null,"app_id":null,"app_version":null},"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray())
                else -> standardMockResponses(method, path, body)
            }
        }

        val result = completeSyncRunDetailed(
            openStores = { stores },
            spoolDir = spoolDir,
            drainStore = drainStore,
            openClient = { _, _ -> busyClient },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
            customImportStore = importStore,
            now = { nowMs },
            scheduleImportRetry = { delayMs, allowAppend ->
                scheduled += delayMs to allowAppend
                true
            },
        )
        assertEquals(SyncOutcome.RETRY, result.outcome)
        assertFalse(result.importRetryScheduled, "segment failure must still propagate Result.retry()")
        assertEquals(listOf(15_000L to false), scheduled)
    }

    @Test
    fun resumableImportBudgetYieldReturnsSuccessAndSchedulesFollowUp() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)
        confirmCurrentJournal(graph, stores.journalConfirmationStore, "sha256:cert-1")
        stores.journalVersionStore.save(JournalVersionRecord("home-1", "sha256:ca-1", "2.1.0"))

        val importRoot = temp.newFolder().toPath()
        val importDao = InMemoryImportDao()
        var nowMs = 3_000_000L
        val importStore = ImportCustodyStore(root = importRoot, dao = importDao, clock = { nowMs })
        val id = importStore.begin("file")!!
        val bytes = ByteArray(1024) { (it % 251).toByte() }
        Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), bytes)
        assertTrue(importStore.publish(id, "big.bin", "application/octet-stream", bytes.size.toLong()))

        var followUpCount = 0
        val client = MockPlHttpClient { method, path, body ->
            when {
                method == "GET" && path == "/api/system/status" ->
                    HttpResponse(200, emptyMap(), """{"capabilities":["resumable_import_uploads"]}""".toByteArray())
                method == "GET" && path == "/app/import/api/sources" ->
                    HttpResponse(200, emptyMap(), """{"sources":[],"resumable":{"threshold_bytes":512,"chunk_bytes":400,"max_file_bytes":100000}}""".toByteArray())
                method == "POST" && path == "/app/import/api/uploads" ->
                    HttpResponse(201, emptyMap(), """{"status":"open","client_item_id":"$id","upload_id":"upl_budget","next_offset":0,"total_bytes":1024,"chunk_bytes":400}""".toByteArray())
                method == "PUT" && path == "/app/import/api/uploads/upl_budget?offset=0" -> {
                    // Advance fake clock past the worker budget after the first chunk succeeds.
                    nowMs += 10_000L
                    HttpResponse(200, emptyMap(), """{"upload_id":"upl_budget","next_offset":400,"total_bytes":1024,"complete":false}""".toByteArray())
                }
                path == "/app/network/api/clients/self" ->
                    HttpResponse(200, emptyMap(), """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"2.1.0"},"reported":{"name":"Phone","platform":null,"device_type":null,"app_id":null,"app_version":null},"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray())
                else -> standardMockResponses(method, path, body)
            }
        }

        val result = completeSyncRunDetailed(
            openStores = { stores },
            spoolDir = temp.newFolder(),
            drainStore = FakeDrainStore(),
            openClient = { _, _ -> client },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
            customImportStore = importStore,
            now = { nowMs },
            importTimeBudgetMs = 5_000L,
            scheduleFollowUp = { followUpCount++ },
        )
        assertEquals(SyncOutcome.SUCCESS, result.outcome)
        assertFalse(result.importRetryScheduled)
        assertEquals(1, followUpCount)
        assertEquals(400L, importStore.item(id)!!.uploadOffset)
        assertEquals("paused", importStore.items("home-1", "2.1.0").single().uploadPhase)
    }

    @Test
    fun inFlightResumableImportDoesNotTriggerFollowUpLoop() {
        val (stores, graph, _) = createStores(enablePush = false)
        graph.installOrReplace(testHome("sha256:cert-1"), testCred(), DirectEndpoint("10.0.0.1", 7657), true)
        confirmCurrentJournal(graph, stores.journalConfirmationStore, "sha256:cert-1")
        stores.journalVersionStore.save(JournalVersionRecord("home-1", "sha256:ca-1", "2.1.0"))

        val importRoot = temp.newFolder().toPath()
        val importDao = InMemoryImportDao()
        val uidtStore = ImportCustodyStore(root = importRoot, dao = importDao, clock = { 3_000_000L })
        val workerStore = ImportCustodyStore(root = importRoot, dao = importDao, clock = { 3_000_000L })
        val id = uidtStore.begin("file")!!
        val bytes = ByteArray(1024) { (it % 251).toByte() }
        Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), bytes)
        assertTrue(uidtStore.publish(id, "big.bin", "application/octet-stream", bytes.size.toLong()))

        // Simulate API 34+ UIDT ImportUploadJobService actively streaming this item.
        assertEquals(ImportChange.DONE, uidtStore.beginExchange(id, "home-1", "2.1.0"))
        try {
            var followUpCount = 0
            val client = MockPlHttpClient { method, path, body ->
                standardMockResponses(method, path, body)
            }
            val result = completeSyncRunDetailed(
                openStores = { stores },
                spoolDir = temp.newFolder(),
                drainStore = FakeDrainStore(),
                openClient = { _, _ -> client },
                localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
                customImportStore = workerStore,
                now = { 3_000_000L },
                scheduleFollowUp = { followUpCount++ },
            )
            assertEquals(SyncOutcome.SUCCESS, result.outcome)
            assertFalse(result.importRetryScheduled)
            assertEquals(0, followUpCount, "concurrent SyncWorker must not spin follow-ups for an in-flight UIDT item")
            assertTrue(client.requests.none { it.path.startsWith("/app/import/api/") })
        } finally {
            uidtStore.endExchange(id)
        }
    }

    private fun admission(
        client: PlHttpClient,
        removed: () -> Boolean = { false },
        onRemoved: () -> Unit = {},
    ): KeyedJournal.Admission {
        val browser = object : JournalBrowserUpstream {
            override val isPoisoned = false
            override fun close() {}
            override fun request(
                method: String, path: String, headers: Map<String, String>, body: ByteArray?,
            ): BrowserHttpResponse = error("unexpected browser request")
        }
        return KeyedJournal.State().adopt(
            app.solstone.core.identity.PairingGeneration("keyed", "sha256:device"), "sha256:ca",
            client, browser, removed, { false }, onRemoved = onRemoved,
        ) as KeyedJournal.Admission
    }

    @Test
    fun keyedGlowDeliversOnlyWhenSupportedAndRetainsAnUnconfirmedFinish() {
        val record = FileJournalDeliveryStore(File(temp.newFolder(), "journal_delivery.json"))
        val stores = createStores().first.copy(journalDeliveryStore = record)
        val spool = temp.newFolder()
        // Only a glow here, so only a glow can be what the journal took in.
        val store = FakeDrainStore()
        val root = temp.newFolder()
        val queue = GlowDelivery(root)
        val host = object : GlowWorkerHost {
            override fun pendingGlows() = queue.pending()
            override fun glowsHeldForJournal() = queue.heldForJournal()
            override fun holdsBackGlows() = false
            override fun hasRefusedGlows() = false
            override fun deliverGlow(
                client: PlHttpClient, fingerprint: String, onTakenIn: () -> Unit, current: () -> Boolean,
            ): app.solstone.core.observer.GlowResult {
                assertEquals("sha256:device", fingerprint)
                queue.pair(fingerprint)
                return queue.sync(client, fingerprint, onTakenIn, current)
            }
        }
        var supported = false
        var retire = true
        val uploads = mutableListOf<String>()
        lateinit var active: KeyedJournal.Admission
        val http = MockPlHttpClient { method, path, body ->
            when {
                path == "/api/system/status" -> {
                    val caps = if (supported) """["glow"]""" else "[]"
                    HttpResponse(200, emptyMap(), """{"capabilities":$caps}""".toByteArray())
                }
                path.endsWith("/bundle") -> HttpResponse(503, emptyMap(), byteArrayOf())
                path.startsWith("/app/devices/ingest/glow/") -> {
                    val bytes = checkNotNull(body)
                    val fields = app.solstone.core.pl.parseJson(bytes.decodeToString()) as Map<*, *>
                    val receipt = mutableMapOf("id" to checkNotNull(fields["id"]),
                        "sha256" to java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                            .joinToString("") { "%02x".format(it) })
                    fields["index"]?.let { receipt["index"] = it }
                    uploads.add(path.substringAfterLast('/'))
                    if (retire && path.endsWith("/finish")) active.close()
                    HttpResponse(201, emptyMap(), app.solstone.core.pl.toJson(receipt).toByteArray())
                }
                else -> standardMockResponses(method, path, body)
            }
        }
        active = admission(http)
        fun run() = executeSyncRun(
            stores, spoolDir = spool, drainStore = store, acquireKeyed = { active }, glowHost = host,
            openClient = { _, _ -> error("legacy") },
        )
        GlowCapture.open(root, java.time.OffsetDateTime.now()).apply {
            typing(0)
            edit("test", 1)
            finish(1)
            seal()
        }
        run()
        assertTrue(uploads.isEmpty())
        supported = true
        run()
        assertEquals(listOf("part", "finish"), uploads)
        assertFalse(active.current())
        assertEquals(1, queue.pending())
        assertNull(record.last())
        retire = false
        active = admission(http)
        run()
        assertEquals("finish", uploads.last())
        assertEquals(0, queue.pending())
        assertEquals("keyed", record.last()?.instanceId)
        active.close()
    }

    @Test
    fun onlyACurrentAdmissionCanDrainAndOrdinaryHttpRefusalDoesNotRemoveIt() {
        val (stores, _, port) = createStores()
        val spool = temp.newFolder()
        val (store, ids) = setupSpoolAndDrainStore(spool)
        var status = 401
        var cancelled = false
        var cancelAfterStatus = false
        var legacyOpens = 0
        val http = MockPlHttpClient { method, path, body ->
            if (path == "/app/network/api/status") {
                cancelled = cancelAfterStatus
                HttpResponse(status, emptyMap(), ByteArray(0))
            } else standardMockResponses(method, path, body)
        }
        val active = admission(http)
        fun run(result: KeyedJournal.Result) = executeSyncRun(
            stores, spoolDir = spool, drainStore = store, acquireKeyed = { result },
            openClient = { _, _ -> legacyOpens++; http }, cancelled = { cancelled },
        ).outcome
        assertEquals(SyncOutcome.RETRY, run(KeyedJournal.Unavailable))
        assertEquals(SyncOutcome.FAILURE, run(KeyedJournal.Removed(active.pairing)))
        assertEquals(SyncOutcome.FAILURE, run(KeyedJournal.Empty))
        assertTrue(http.requests.isEmpty())
        for (code in listOf(401, 403)) {
            status = code
            assertEquals(SyncOutcome.RETRY, run(active))
            assertTrue(active.current())
        }
        status = 200
        cancelAfterStatus = true
        assertEquals(SyncOutcome.RETRY, run(active))
        assertTrue(http.requests.all { it.path == "/app/network/api/status" })
        assertTrue(ids.all { store.row(it).state == QueueState.SEALED })
        cancelAfterStatus = false
        cancelled = false
        assertEquals(SyncOutcome.SUCCESS, run(active))
        assertTrue(ids.all { store.row(it).state == QueueState.EVICTED })
        assertEquals(2, http.requests.count { it.path == INGEST_PATH })
        assertFalse(http.requests.any { it.path.contains("relay") || it.path.contains("/api/push/") })
        assertTrue(port!!.registeredVapidKeys.isEmpty())
        assertEquals(0, legacyOpens)
        assertTrue(active.current())
    }

    @Test
    fun keyedSyncRegistersAndDeregistersPushOverAdmission() {
        val (baseStores, _, _) = createStores(enablePush = false)
        val keyedGen = app.solstone.core.identity.PairingGeneration("keyed", "sha256:device")
        val pushDir = temp.newFolder()
        PushRegistrationFile.write(
            File(pushDir, PushRegistrationFile.FILE_NAME),
            PushRegistrationState(ownerOn = true),
        ) {}
        val port = TestDistributorPort()
        val keyBytes = ByteArray(32) { (it + 7).toByte() }
        val pushKeys = object : app.solstone.core.identity.PushKeyAccess {
            override fun readPushKey(generation: app.solstone.core.identity.PairingGeneration) =
                if (generation == keyedGen) keyBytes else null
            override fun obtainPushKey(generation: app.solstone.core.identity.PairingGeneration) =
                if (generation == keyedGen) app.solstone.core.identity.ObtainResult.Obtained(keyBytes)
                else app.solstone.core.identity.ObtainResult.Refused
        }
        val passLatch = java.util.concurrent.atomic.AtomicReference(java.util.concurrent.CountDownLatch(1))
        val pushCoord = PushRegistrationCoordinator(
            directory = pushDir,
            port = port,
            enabled = true,
            pushKeys = pushKeys,
            pairingNow = { keyedGen },
            log = {},
            enqueue = {},
            afterPass = { passLatch.get().countDown() },
        )
        val stores = baseStores.copy(pushKeys = pushKeys, pushRegistration = pushCoord)
        val spool = temp.newFolder()
        val (store, _) = setupSpoolAndDrainStore(spool)
        var legacyOpens = 0
        val http = MockPlHttpClient { method, path, body ->
            if (method == "DELETE" && path == "/api/push/register") {
                HttpResponse(204, emptyMap(), ByteArray(0))
            } else {
                standardMockResponses(method, path, body)
            }
        }
        val active = admission(http)
        fun runSync(): SyncOutcome {
            val latch = java.util.concurrent.CountDownLatch(1)
            passLatch.set(latch)
            val outcome = executeSyncRun(
                stores, spoolDir = spool, drainStore = store,
                acquireKeyed = { active },
                openClient = { _, _ -> legacyOpens++; http },
            ).outcome
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            return outcome
        }

        // Pass 1: fetches VAPID key and registers with UnifiedPush distributor.
        assertEquals(SyncOutcome.SUCCESS, runSync())
        assertEquals(1, http.requests.count { it.method == "GET" && it.path == "/api/push/vapid-key" })
        assertEquals(1, port.registeredVapidKeys.size)
        assertFalse(http.requests.any { it.path.contains("relay") })
        assertEquals(0, legacyOpens)

        // Distributor delivers endpoint; Pass 2 posts registration with keyed push key.
        pushCoord.onNewEndpoint("https://push.example/ep-1", "p256dh-val", "auth-val")
        assertEquals(SyncOutcome.SUCCESS, runSync())
        assertEquals(1, http.requests.count { it.method == "POST" && it.path == "/api/push/register" })
        assertEquals(app.solstone.core.push.PushDeliveryState.Ready, pushCoord.deliveryState)
        assertEquals(0, legacyOpens)

        // Transiently closed admission makes zero /api/push/ requests and does not overwrite Ready with Off.
        val beforeClosed = http.requests.count { it.path.startsWith("/api/push/") }
        val transient = admission(http)
        transient.close()
        val closedLatch = java.util.concurrent.CountDownLatch(1)
        passLatch.set(closedLatch)
        pushCoord.onUsableConnection(
            generation = keyedGen,
            openClient = { transient.upload() },
        )
        assertTrue(closedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(beforeClosed, http.requests.count { it.path.startsWith("/api/push/") })
        assertEquals(app.solstone.core.push.PushDeliveryState.Ready, pushCoord.deliveryState)

        // Owner turns off push; Pass 3 deletes registration from the journal.
        pushCoord.setOwnerOn(false)
        assertEquals(SyncOutcome.SUCCESS, runSync())
        assertEquals(1, http.requests.count { it.method == "DELETE" && it.path == "/api/push/register" })

        // Pass 4 with ownerOn=false and no pending deletes makes no /api/push/ requests.
        val pushCountBefore = http.requests.count { it.path.startsWith("/api/push/") }
        assertEquals(SyncOutcome.SUCCESS, runSync())
        assertEquals(pushCountBefore, http.requests.count { it.path.startsWith("/api/push/") })
        active.close()

        // Mid-sync revocation clears journalPushOn synchronously via onRemoved even when executeSyncRun returns RETRY.
        var midRemoved = false
        val revokingHttp = MockPlHttpClient { method, path, body ->
            if (path == "/app/network/api/status") {
                midRemoved = true
                HttpResponse(500, emptyMap(), ByteArray(0))
            } else standardMockResponses(method, path, body)
        }
        val revokingAdmission = admission(revokingHttp, removed = { midRemoved }, onRemoved = { forgetPushAfterCleared(stores) })
        pushCoord.setOwnerOn(true)
        assertTrue(stores.journalPushOn)
        assertEquals(
            SyncOutcome.RETRY,
            executeSyncRun(
                stores, spoolDir = spool, drainStore = store,
                acquireKeyed = { revokingAdmission },
                openClient = { _, _ -> legacyOpens++; revokingHttp },
            ).outcome,
        )
        assertFalse(stores.journalPushOn)
        assertEquals(0, legacyOpens)
        pushCoord.close()
    }

    @Test
    fun foreignImportStateMustBeProvenClearBeforeTheFirstKeyedRequest() {
        val (stores, _, _) = createStores()
        val dao = InMemoryImportDao()
        val root = temp.newFolder().toPath()
        val imports = ImportCustodyStore(root, dao)
        fun item(): String {
            val id = imports.begin("file")!!
            val dir = root.resolve(".staging").resolve(id)
            Files.write(dir.resolve("payload"), byteArrayOf(1))
            Files.write(dir.resolve("caption.txt"), "a caption".toByteArray())
            assertTrue(imports.publish(id, "doc.pdf", "application/pdf", 1L))
            return id
        }
        val id = item()
        dao.rows[id] = dao.rows.getValue(id).copy(uploadId = "old", uploadInstanceId = "prior", uploadResumable = true)
        val review = item()
        dao.rows[review] = dao.rows.getValue(review).copy(
            state = app.solstone.platform.persistence.room.IMPORT_STATE_READY_TO_REVIEW,
            reviewImportId = "20260510_101500", reviewInstanceId = "prior",
        )
        val version = java.util.concurrent.atomic.AtomicReference("2.0.85")
        fun json(text: String) = HttpResponse(200, mapOf("content-type" to "application/json"), text.toByteArray())
        val http = MockPlHttpClient { method, path, body ->
            when (path) {
                "/api/system/status" -> json("""{"version":{"current":"${version.get()}"}}""")
                "/app/network/api/clients/self" -> json("""{"protocol_version":1,"revision":1,"reported":null,"owner_label":null,"display_label":"Phone","updated_at":null,"journal":{"name":"Home Journal","version":"${version.get()}"}}""")
                "/app/import/api/save" -> json("""{"status":"staged","client_item_id":"prior","recommended_action":"start","path":"/imports/20261019_101500/doc.pdf","timestamp":"20261019_101500","replay":false}""")
                "/app/import/api/start" -> json("""{"status":"ok","task_id":"t1","import_id":"20261019_101500"}""")
                else -> standardMockResponses(method, path, body)
            }
        }
        val active = admission(http)
        fun run() = executeSyncRun(
            stores, spoolDir = temp.newFolder(), drainStore = FakeDrainStore(),
            customImportStore = imports, acquireKeyed = { active },
        ).outcome
        dao.blockUpdate = id
        dao.failRead = 3
        assertEquals(SyncOutcome.RETRY, run())
        assertEquals(null, dao.rows.getValue(review).reviewImportId)
        assertEquals("old", dao.rows.getValue(id).uploadId)
        assertEquals(SyncOutcome.RETRY, run())
        assertTrue(http.requests.isEmpty())
        for (name in listOf(id, review)) assertTrue(Files.exists(root.resolve(name).resolve("payload")))
        dao.blockUpdate = null
        run()
        assertEquals(null, dao.rows.getValue(id).uploadId)
        assertTrue(http.requests.none { it.path.startsWith("/app/import") })
        assertEquals("2.0.85", stores.journalVersionStore.load()?.version)
        stores.journalVersionCoordinator.onIdentityChanged()
        version.set("2.0.111")
        assertEquals(SyncOutcome.SUCCESS, run())
        assertEquals(2, http.requests.count { it.path == "/app/import/api/start" })
        val writes = http.requests.filter { it.path == "/app/import/api/save" }
        assertEquals(2, writes.size)
        assertTrue(writes.all { "a caption" in it.body!!.decodeToString() })
        assertTrue(http.requests.none { "20260510_101500" in it.path || "old" in it.path })
    }

    @Test
    fun anInFlightExchangeHoldsTheDrainAndASameJournalSessionSurvives() {
        val dao = InMemoryImportDao()
        val root = temp.newFolder().toPath()
        val imports = ImportCustodyStore(root, dao)
        val id = imports.begin("file")!!
        Files.write(root.resolve(".staging").resolve(id).resolve("payload"), byteArrayOf(1, 2, 3))
        assertTrue(imports.publish(id, "doc.pdf", "application/pdf", 3L))
        assertEquals(ImportChange.DONE, imports.beginExchange(id, "first", "2.0.111"))
        try {
            dao.rows[id] = dao.rows.getValue(id).copy(
                uploadId = "keep", uploadInstanceId = "first", uploadOffset = 2L, uploadResumable = true,
            )
            assertFalse(imports.prepareForJournal("second"))
        } finally {
            imports.endExchange(id)
        }
        assertTrue(imports.prepareForJournal("first"))
        assertEquals("keep", dao.rows.getValue(id).uploadId)
        assertEquals(2L, dao.rows.getValue(id).uploadOffset)
        assertTrue(imports.prepareForJournal("second"))
        assertEquals(null, dao.rows.getValue(id).uploadId)
        assertEquals(0L, dao.rows.getValue(id).uploadOffset)
        assertContentEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(root.resolve(id).resolve("payload")))
    }

    @Test
    fun keyedAbortAndReconcileHandleUploadNotFoundIoErrorsBlankAndResetCount() {
        val (stores, _, _) = createStores()
        stores.publisher.forget()
        val dao = InMemoryImportDao()
        val root = temp.newFolder().toPath()
        val imports = ImportCustodyStore(root, dao)

        // Blank uploadId/expectedInstanceId never dial.
        assertFalse(abortRemoteUploadForPairing("i", 1L, stores, "", "keyed", acquireKeyed = { error("no dial") }))
        assertFalse(abortRemoteUploadForPairing("i", 1L, stores, "u", "", acquireKeyed = { error("no dial") }))

        // Cross-instance reset with no review candidates returns true without dialing.
        val reviewId = imports.begin("file")!!
        Files.write(root.resolve(".staging").resolve(reviewId).resolve("payload"), byteArrayOf(1))
        assertTrue(imports.publish(reviewId, "r.pdf", "application/pdf", 1L))
        dao.rows[reviewId] = dao.rows.getValue(reviewId).copy(
            state = app.solstone.platform.persistence.room.IMPORT_STATE_READY_TO_REVIEW,
            reviewImportId = "20260510_101500",
            reviewInstanceId = "other-journal",
        )
        val keyed = KeyedJournal.forTest(
            confirmed = {
                app.solstone.platform.identity.file.KeyedSetup.StoredPairing(
                    app.solstone.core.identity.PairingGeneration("keyed", "sha256:device"),
                    "sha256:ca",
                    isRelay = false,
                )
            },
        )
        val keyedStores = stores.copy(keyedEnabled = true, keyedJournalOverride = keyed)
        assertTrue(reconcileReviewImportsForPairing(keyedStores, imports))
        assertEquals(null, dao.rows.getValue(reviewId).reviewImportId)

        // UploadNotFound -> true, IOException -> false, mismatch -> false.
        val notFound = admission(MockPlHttpClient { _, _, _ -> HttpResponse(404, emptyMap(), ByteArray(0)) })
        assertTrue(abortRemoteUploadForPairing("i", 1L, stores, "u1", "keyed", acquireKeyed = { notFound }))
        assertFalse(abortRemoteUploadForPairing("i", 1L, stores, "u1", "wrong-home", acquireKeyed = { notFound }))
        notFound.close()

        val throwing = admission(MockPlHttpClient { _, _, _ -> throw java.io.IOException("dropped") })
        assertFalse(abortRemoteUploadForPairing("i", 1L, stores, "u1", "keyed", acquireKeyed = { throwing }))
        throwing.close()

        // Open -> DELETE -> true, AuthStop -> false without writing pairingRefusalStore, gate closed -> false.
        val openAndDelete = admission(MockPlHttpClient { method, _, _ ->
            when (method) {
                "GET" -> HttpResponse(200, mapOf("content-type" to "application/json"), """{"status":"open","client_item_id":"i","upload_id":"u1","next_offset":0,"total_bytes":1,"chunk_bytes":1}""".toByteArray())
                "DELETE" -> HttpResponse(200, mapOf("content-type" to "application/json"), """{"status":"deleted"}""".toByteArray())
                else -> error("unexpected $method")
            }
        })
        assertTrue(abortRemoteUploadForPairing("i", 1L, stores, "u1", "keyed", acquireKeyed = { openAndDelete }))

        val prevClosed = SyncDrainGate.closed
        SyncDrainGate.closed = { true }
        try {
            assertFalse(abortRemoteUploadForPairing("i", 1L, stores, "u1", "keyed", acquireKeyed = { error("no dial") }))
            assertFalse(reconcileReviewImportsForPairing(stores, imports, acquireKeyed = { error("no dial") }))
        } finally {
            SyncDrainGate.closed = prevClosed
        }
        openAndDelete.close()

        val refusalStore = app.solstone.platform.identity.file.FilePairingRefusalStore(temp.newFile())
        val refStores = stores.copy(pairingRefusalStore = refusalStore)
        val authStop = admission(MockPlHttpClient { _, _, _ -> HttpResponse(401, emptyMap(), ByteArray(0)) })
        assertFalse(abortRemoteUploadForPairing("i", 1L, refStores, "u1", "keyed", acquireKeyed = { authStop }))
        assertFalse(refusalStore.refusedFor(authStop.pairing))
        authStop.close()

        // reconcileReviewImportsForPairing returns false on Removed without poisoning pairingRefusalStore.
        val reviewId2 = imports.begin("file")!!
        Files.write(root.resolve(".staging").resolve(reviewId2).resolve("payload"), byteArrayOf(2))
        assertTrue(imports.publish(reviewId2, "r2.pdf", "application/pdf", 1L))
        dao.rows[reviewId2] = dao.rows.getValue(reviewId2).copy(
            state = app.solstone.platform.persistence.room.IMPORT_STATE_READY_TO_REVIEW,
            reviewImportId = "20260510_101501",
            reviewInstanceId = "keyed",
        )
        assertFalse(
            reconcileReviewImportsForPairing(
                refStores,
                imports,
                acquireKeyed = { KeyedJournal.Removed(app.solstone.core.identity.PairingGeneration("keyed", "sha256:device")) },
            ),
        )
        assertFalse(refusalStore.refusedFor(app.solstone.core.identity.PairingGeneration("keyed", "sha256:device")))
    }

    @Test
    fun keyedVersionRefreshOutlivesWorkerCancellationAndTracksTransfer() {
        val (baseStores, _, _) = createStores()
        baseStores.publisher.forget()
        val spool = temp.newFolder()
        val (drainStore, _) = setupSpoolAndDrainStore(spool)
        val metaEntered = java.util.concurrent.CountDownLatch(1)
        val metaRelease = java.util.concurrent.CountDownLatch(1)
        val sawTransfer = java.util.concurrent.atomic.AtomicBoolean(false)
        val baseHttp = MockPlHttpClient { method, path, body ->
            when (path) {
                "/api/system/status" -> HttpResponse(200, mapOf("content-type" to "application/json"), """{"version":{"current":"2.0.112"}}""".toByteArray())
                "/app/network/api/clients/self" -> {
                    metaEntered.countDown()
                    metaRelease.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    HttpResponse(200, mapOf("content-type" to "application/json"), """{"protocol_version":1,"revision":1,"reported":null,"owner_label":null,"display_label":"Phone","updated_at":null,"journal":{"name":"Home","version":"2.0.112"}}""".toByteArray())
                }
                else -> standardMockResponses(method, path, body)
            }
        }
        val http = object : PlHttpClient by baseHttp {
            override fun requestStreaming(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: app.solstone.core.pl.StreamingBody,
                maxResponseBytes: Int,
            ): HttpResponse {
                if (SyncTransferActivity.tracker.isActivelyTransferring()) sawTransfer.set(true)
                return baseHttp.requestStreaming(method, path, headers, body, maxResponseBytes)
            }
        }
        var workerCancelled = false
        val active = admission(http)
        try {
            assertEquals(
                SyncOutcome.SUCCESS,
                executeSyncRun(
                    baseStores,
                    spoolDir = spool,
                    drainStore = drainStore,
                    acquireKeyed = { active },
                    cancelled = { workerCancelled },
                ).outcome,
            )
            // Simulate SyncWorker.doWork() exiting before async metadata refresh finishes.
            workerCancelled = true
            assertTrue(metaEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val updated = java.util.concurrent.CountDownLatch(1)
            val remove = baseStores.journalVersionCoordinator.addListener { updated.countDown() }
            try {
                metaRelease.countDown()
                assertTrue(updated.await(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                remove()
            }
            val reading = baseStores.journalVersionCoordinator.currentReading("keyed", "sha256:ca")
            assertEquals(app.solstone.core.pl.JournalVersionFreshness.CURRENT, reading.freshness)
            assertEquals("Home", baseStores.journalVersionStore.load()?.name)
            assertTrue(sawTransfer.get())
        } finally {
            metaRelease.countDown()
            active.close()
        }
    }

    @Test
    fun reactive4401RefreshTransientFailureResetsImportOnlyRetry() {
        val (stores, graph, _) = createStores(enablePush = false)
        val nowSec = System.currentTimeMillis() / 1000L
        val expSec = nowSec + 86_400L * 30L
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        val token = enc.encodeToString("""{"alg":"EdDSA","typ":"JWT"}""".toByteArray()) + "." +
            enc.encodeToString(
                """{"iss":"https://link.solstone.app","sub":"instance:home-1","aud":"spl-relay","scope":"session.dial","ver":2,"instance_id":"home-1","iat":${nowSec - 60L},"exp":$expSec,"jti":"j1"}"""
                    .toByteArray(),
            ) + ".sig"
        val home = testHome().copy(deviceToken = token, expiresAt = java.time.Instant.ofEpochSecond(expSec).toString())
        graph.installOrReplace(home, testCred(), null, false)
        stores.journalConfirmationStore.confirm(home.clientCertFingerprint)
        stores.journalVersionStore.save(JournalVersionRecord(home.instanceId, home.caChainFingerprint, "2.1.0"))

        val importRoot = temp.newFolder().toPath()
        val dao = InMemoryImportDao()
        val nowMs = 1_000_000L
        val imports = ImportCustodyStore(importRoot, dao, clock = { nowMs })
        val id = imports.begin("file")!!
        Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), byteArrayOf(1, 2, 3))
        assertTrue(imports.publish(id, "small.bin", "application/octet-stream", 3L))

        val spool = temp.newFolder()
        val drainStore = FakeDrainStore()
        var allowAppendSaw: Boolean? = null
        var posterCalls = 0
        val result = executeSyncRun(
            stores = stores,
            spoolDir = spool,
            drainStore = drainStore,
            customImportStore = imports,
            now = { nowMs },
            localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
            scheduleImportRetry = { _, allowAppend ->
                allowAppendSaw = allowAppend
                true
            },
            poster = HttpsPoster { _, _, _ ->
                posterCalls++
                HttpResponse(500, emptyMap(), ByteArray(0))
            },
            openClient = { _, _ ->
                MockPlHttpClient { method, path, _ ->
                    when (path) {
                        "/app/network/api/status" -> HttpResponse(200, emptyMap(), ByteArray(0))
                        "/api/system/status" -> HttpResponse(200, emptyMap(), """{"capabilities":[]}""".toByteArray())
                        "/app/network/api/clients/self" -> HttpResponse(
                            200,
                            emptyMap(),
                            """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"2.1.0"},"reported":null,"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray(),
                        )
                        "/app/import/api/save" -> throw RelayWebSocketClosedException(4401, "expired")
                        else -> standardMockResponses(method, path, null)
                    }
                }
            },
        )

        assertEquals(1, posterCalls)
        assertEquals(SyncOutcome.RETRY, result.outcome)
        assertFalse(result.importRetryScheduled)
        assertEquals(false, allowAppendSaw)
    }

    @Test
    fun dedicatedImportRunnerDefersLargeAndResumableWithoutSpinWhilePreservingForeignPickupAndStagedStart() {
        val (stores, graph, _) = createStores(enablePush = false)
        val home = testHome()
        graph.installOrReplace(home, testCred(), DirectEndpoint("10.0.0.1", 7657), true)
        stores.journalConfirmationStore.confirm(home.clientCertFingerprint)
        stores.journalVersionStore.save(JournalVersionRecord(home.instanceId, home.caChainFingerprint, "2.1.0"))

        val nowMs = 1_000_000L
        fun addFile(store: ImportCustodyStore, root: java.nio.file.Path, name: String, size: Int): String {
            val id = store.begin("file")!!
            Files.write(root.resolve(".staging").resolve(id).resolve("payload"), ByteArray(size) { 7 })
            assertTrue(store.publish(id, name, "application/octet-stream", size.toLong()))
            return id
        }
        fun importClient(savedNames: MutableList<String>, startedPaths: MutableList<String>): PlHttpClient =
            MockPlHttpClient { method, path, body ->
                when (path) {
                    "/app/network/api/status" -> HttpResponse(200, emptyMap(), ByteArray(0))
                    "/api/system/status" -> HttpResponse(200, emptyMap(), """{"capabilities":[]}""".toByteArray())
                    "/app/network/api/clients/self" -> HttpResponse(
                        200,
                        emptyMap(),
                        """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"2.1.0"},"reported":null,"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray(),
                    )
                    "/app/import/api/save" -> {
                        val bodyText = body?.decodeToString().orEmpty()
                        val itemId = Regex("""name="client_item_id"\r\n\r\n([^\r\n]+)""").find(bodyText)!!.groupValues[1]
                        val filename = Regex("""filename="([^"]+)"""").find(bodyText)!!.groupValues[1]
                        savedNames += filename
                        HttpResponse(
                            200,
                            emptyMap(),
                            """{"status":"staged","client_item_id":"$itemId","recommended_action":"start","path":"/imports/20261125_120001/$filename","timestamp":"20261125_120001","replay":false}""".toByteArray(),
                        )
                    }
                    "/app/import/api/start" -> {
                        val text = body?.decodeToString().orEmpty()
                        startedPaths += text
                        HttpResponse(200, emptyMap(), """{"status":"ok","task_id":"t1","import_id":"20261125_120001"}""".toByteArray())
                    }
                    else -> standardMockResponses(method, path, body)
                }
            }

        val activeHost = object : ImportUploadRunnerHost {
            override fun isDedicatedImportRunnerActiveOrPending(): Boolean = true
            override fun dedicatedImportThresholdBytes(instanceId: String): Long = 1_000L
        }
        val inactiveHost = object : ImportUploadRunnerHost {
            override fun isDedicatedImportRunnerActiveOrPending(): Boolean = false
            override fun dedicatedImportThresholdBytes(instanceId: String): Long = 1_000L
        }

        // 1. Active/pending dedicated runner defers large & same-instance resumable items (eligible AND backed-off)
        //    with zero follow-up and zero retry scheduling, while delivering the small item cleanly.
        run {
            val root = temp.newFolder().toPath()
            val dao = InMemoryImportDao()
            val imports = ImportCustodyStore(root, dao, clock = { nowMs })
            val smallId = addFile(imports, root, "small.bin", 100)
            val largeEligibleId = addFile(imports, root, "large.bin", 2_000)
            val largeBackedOffId = addFile(imports, root, "large-backoff.bin", 2_500)
            assertTrue(imports.markRetry(largeBackedOffId, home.instanceId, nowMs))
            val sameInstanceResumableId = addFile(imports, root, "resumable-same.bin", 200)
            dao.rows[sameInstanceResumableId] = dao.rows.getValue(sameInstanceResumableId).copy(
                uploadId = "upl-same",
                uploadInstanceId = home.instanceId,
                uploadResumable = true,
            )

            val savedNames = mutableListOf<String>()
            val started = mutableListOf<String>()
            var followUps = 0
            var retrySchedules = 0
            val result = executeSyncRun(
                stores = stores,
                spoolDir = temp.newFolder(),
                drainStore = FakeDrainStore(),
                customImportStore = imports,
                now = { nowMs },
                importRunnerHost = activeHost,
                localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
                scheduleFollowUp = { followUps++ },
                scheduleImportRetry = { _, _ -> retrySchedules++; true },
                openClient = { _, _ -> importClient(savedNames, started) },
            )
            assertEquals(SyncOutcome.SUCCESS, result.outcome)
            assertEquals(listOf("small.bin"), savedNames)
            assertEquals(0, followUps)
            assertEquals(0, retrySchedules)
            assertEquals(null, dao.byId(smallId))
            assertTrue(dao.byId(largeEligibleId) != null)
            assertTrue(dao.byId(largeBackedOffId) != null)
            assertTrue(dao.byId(sameInstanceResumableId) != null)
        }

        // 2. Small item carrying stale foreign-instance uploadResumable stays owned by SyncWorker
        //    in BOTH delivery AND retry-delay calculation.
        run {
            val root = temp.newFolder().toPath()
            val dao = InMemoryImportDao()
            val imports = ImportCustodyStore(root, dao, clock = { nowMs })
            val foreignSmallId = addFile(imports, root, "foreign-small.bin", 200)
            dao.rows[foreignSmallId] = dao.rows.getValue(foreignSmallId).copy(
                uploadId = "upl-other",
                uploadInstanceId = "other-home",
                uploadResumable = true,
            )
            val foreignBackedOffId = addFile(imports, root, "foreign-backoff.bin", 200)
            assertTrue(imports.markRetry(foreignBackedOffId, home.instanceId, nowMs))
            dao.rows[foreignBackedOffId] = dao.rows.getValue(foreignBackedOffId).copy(
                uploadId = "upl-other-2",
                uploadInstanceId = "other-home",
                uploadResumable = true,
            )
            // Even before resetUploadSessionsForInstanceChange runs, earliestBackoffAtMatching scopes
            // resumableForInstance to the target instance so a foreign upload session stays visible.
            assertTrue(
                imports.earliestBackoffAtMatching(home.instanceId, nowMs) { _, _, byteSize, resumableForInstance ->
                    !resumableForInstance && byteSize < 1_000L
                } != null,
            )

            val savedNames = mutableListOf<String>()
            val started = mutableListOf<String>()
            var retrySchedules = 0
            val result = executeSyncRun(
                stores = stores,
                spoolDir = temp.newFolder(),
                drainStore = FakeDrainStore(),
                customImportStore = imports,
                now = { nowMs },
                importRunnerHost = activeHost,
                localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
                scheduleImportRetry = { _, _ -> retrySchedules++; true },
                openClient = { _, _ -> importClient(savedNames, started) },
            )
            assertEquals(SyncOutcome.SUCCESS, result.outcome)
            assertEquals(listOf("foreign-small.bin"), savedNames)
            assertEquals(1, retrySchedules)
        }

        // 3. Inactive dedicated runner -> SyncWorker picks up and delivers large item (no stranding).
        run {
            val root = temp.newFolder().toPath()
            val dao = InMemoryImportDao()
            val imports = ImportCustodyStore(root, dao, clock = { nowMs })
            val largeId = addFile(imports, root, "picked-up.bin", 2_000)

            val savedNames = mutableListOf<String>()
            val started = mutableListOf<String>()
            val result = executeSyncRun(
                stores = stores,
                spoolDir = temp.newFolder(),
                drainStore = FakeDrainStore(),
                customImportStore = imports,
                now = { nowMs },
                importRunnerHost = inactiveHost,
                localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
                openClient = { _, _ -> importClient(savedNames, started) },
            )
            assertEquals(SyncOutcome.SUCCESS, result.outcome)
            assertEquals(listOf("picked-up.bin"), savedNames)
            assertEquals(null, dao.byId(largeId))
        }

        // 4. Already-staged large item finishes /start even when dedicated runner is active/pending.
        run {
            val root = temp.newFolder().toPath()
            val dao = InMemoryImportDao()
            val imports = ImportCustodyStore(root, dao, clock = { nowMs })
            val stagedLargeId = addFile(imports, root, "staged-large.bin", 2_000)
            assertTrue(imports.markSaved(stagedLargeId, "/imports/20261125_120001/staged-large.bin", "20261125_120001", home.instanceId))

            val savedNames = mutableListOf<String>()
            val started = mutableListOf<String>()
            val result = executeSyncRun(
                stores = stores,
                spoolDir = temp.newFolder(),
                drainStore = FakeDrainStore(),
                customImportStore = imports,
                now = { nowMs },
                importRunnerHost = activeHost,
                localDescriptionProvider = { ClientReportedDescription("Phone", "1.0", "Android", appId = "app.solstone.phone") },
                openClient = { _, _ -> importClient(savedNames, started) },
            )
            assertEquals(SyncOutcome.SUCCESS, result.outcome)
            assertTrue(savedNames.isEmpty())
            assertEquals(1, started.size)
            assertEquals(null, dao.byId(stagedLargeId))
        }
    }

    private class InMemoryImportDao : ImportDao {
        val rows = java.util.concurrent.ConcurrentHashMap<String, ImportItemRow>()
        val recent = java.util.concurrent.ConcurrentHashMap<String, ImportRecentReceiptRow>()
        var delivery: ImportDeliveryRow? = null
        override fun insert(row: ImportItemRow) { rows[row.id] = row }
        var blockUpdate: String? = null
        var failRead: Int? = null
        private var reads = 0
        override fun update(row: ImportItemRow): Int = if (row.id != blockUpdate && rows.containsKey(row.id)) { rows[row.id] = row; 1 } else 0
        override fun delete(id: String): Int = if (rows.remove(id) != null) 1 else 0
        override fun byId(id: String): ImportItemRow? = rows[id]
        override fun all(): List<ImportItemRow> {
            check(++reads != failRead)
            return rows.values.sortedWith(compareBy<ImportItemRow> { it.createdAt }.thenBy { it.id })
        }
        override fun putDelivery(row: ImportDeliveryRow) { delivery = row }
        override fun delivery(): ImportDeliveryRow? = delivery
        override fun putRecentReceipt(row: ImportRecentReceiptRow) { recent[row.id] = row }
        override fun recentReceipts(instanceId: String, cutoff: Long, limit: Int): List<ImportRecentReceiptRow> = emptyList()
        override fun pruneExpiredReceipts(cutoff: Long): Int = 0
        override fun trimRecentReceipts(instanceId: String, keep: Int): Int = 0
        override fun intakeBySource(sourceId: String): SourceIntakeRow? = null
        override fun upsertIntake(row: SourceIntakeRow) = Unit
    }
}
