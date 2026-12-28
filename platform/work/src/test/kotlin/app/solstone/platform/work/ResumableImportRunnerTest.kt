// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.parseJson
import app.solstone.platform.identity.file.FileClientCredentialStore
import app.solstone.platform.identity.file.FileEndpointStore
import app.solstone.platform.identity.file.FileIdentityStore
import app.solstone.platform.identity.file.FileJournalConfirmationStore
import app.solstone.platform.identity.file.FileJournalMarkStore
import app.solstone.platform.identity.file.FileJournalVersionStore
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.SecretProtector
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.ImportDao
import app.solstone.platform.persistence.room.ImportDeliveryRow
import app.solstone.platform.persistence.room.ImportItemRow
import app.solstone.platform.persistence.room.ImportRecentReceiptRow
import app.solstone.platform.persistence.room.SourceIntakeRow
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResumableImportRunnerTest {
    private class MemoryDao : ImportDao {
        val rows = ConcurrentHashMap<String, ImportItemRow>()
        val recent = ConcurrentHashMap<String, ImportRecentReceiptRow>()
        var delivery: ImportDeliveryRow? = null
        override fun insert(row: ImportItemRow) { rows[row.id] = row }
        override fun update(row: ImportItemRow): Int = if (rows.containsKey(row.id)) { rows[row.id] = row; 1 } else 0
        override fun delete(id: String): Int = if (rows.remove(id) != null) 1 else 0
        override fun byId(id: String): ImportItemRow? = rows[id]
        override fun all(): List<ImportItemRow> = rows.values.sortedWith(compareBy<ImportItemRow> { it.createdAt }.thenBy { it.id })
        override fun putDelivery(row: ImportDeliveryRow) { delivery = row }
        override fun delivery(): ImportDeliveryRow? = delivery
        override fun putRecentReceipt(row: ImportRecentReceiptRow) { recent[row.id] = row }
        override fun recentReceipts(instanceId: String, cutoff: Long, limit: Int): List<ImportRecentReceiptRow> = emptyList()
        override fun pruneExpiredReceipts(cutoff: Long): Int = 0
        override fun trimRecentReceipts(instanceId: String, keep: Int): Int = 0
        override fun intakeBySource(sourceId: String): SourceIntakeRow? = null
        override fun upsertIntake(row: SourceIntakeRow) = Unit
    }

    private val fakeProtector = object : SecretProtector {
        override fun protect(plaintext: ByteArray) = plaintext
        override fun unprotect(wrapped: ByteArray) = wrapped
    }

    private fun testStores(baseDir: Path, endpoints: List<DirectEndpoint> = listOf(DirectEndpoint("10.0.0.1", 7657))): SyncStores {
        val dir = baseDir.resolve("stores").toFile().apply { mkdirs() }
        val identFile = File(dir, "identity.tsv")
        val credFile = File(dir, "credential.pem")
        val epFile = File(dir, "endpoint.txt")
        val commitFile = File(dir, "pairing.commit")
        val confirmFile = File(dir, "journal_confirmation.json")
        val jvFile = File(dir, "journal_version.tsv")
        val jmFile = File(dir, "journal_mark.json")
        val pushKeyFile = File(dir, "push-key.bin")

        val graph = FilePairingGraph(
            identityFile = identFile,
            credentialFile = credFile,
            endpointFile = epFile,
            commitMarkerFile = commitFile,
            protector = fakeProtector,
            pushKeyFile = pushKeyFile,
            pushKeyProtector = fakeProtector,
        )
        val home = PairedHome(
            instanceId = "home-1",
            homeLabel = "Home",
            relayOrigin = null,
            caChainFingerprint = "sha256:ca-1",
            clientCertFingerprint = "sha256:cert-1",
            observerHandle = "obs",
            deviceToken = null,
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val cred = ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey-1\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert-1\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca-1\n-----END CERTIFICATE-----\n"),
        )
        graph.installOrReplace(home, cred, endpoints.first(), true, directEndpoints = endpoints)

        val mutator = PublisherIdentityMutatorAdapter(graph)
        val jvStore = FileJournalVersionStore(jvFile).apply {
            save(JournalVersionRecord("home-1", "sha256:ca-1", "2.1.0"))
        }
        val jmStore = FileJournalMarkStore(jmFile)
        val confirmStore = FileJournalConfirmationStore(confirmFile).apply {
            confirm("sha256:cert-1")
        }

        return SyncStores(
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
            pushRegistration = null,
        )
    }

    @Test
    fun reviewAndAbortEachUseOneWorkingRouteAndAbortChecksStatusFirst() {
        val root = Files.createTempDirectory("import-control-dials")
        try {
            val endpoints = (1..2).map { DirectEndpoint("10.0.0.$it", 7657) }
            val stores = testStores(root, endpoints)
            val importRoot = Files.createDirectories(root.resolve("imports"))
            val store = ImportCustodyStore(root = importRoot, dao = MemoryDao(), clock = { 10_000L })
            val id = store.begin("file")!!
            Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), ByteArray(700))
            assertTrue(store.publish(id, "file.bin", "application/octet-stream", 700L))
            val stamp = "20261125_120001"
            store.recordReviewRequired(id, stamp, "review", "file", null, "home-1")
            val requests = mutableListOf<String>()
            val open: (SyncTransport, ClientCredential) -> PlHttpClient = { route, _ ->
                if ((route as SyncTransport.Direct).endpoint == endpoints.first()) throw IOException("offline")
                object : CloseablePlHttpClient {
                    override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
                        requests += "$method $path"
                        return when {
                            path.endsWith(stamp) -> HttpResponse(404, emptyMap(), ByteArray(0))
                            method == "GET" -> HttpResponse(200, emptyMap(),
                                """{"status":"open","client_item_id":"$id","upload_id":"upl_run","next_offset":0,"total_bytes":700,"chunk_bytes":524288,"phase":"sending"}""".toByteArray(),
                            )
                            else -> HttpResponse(200, emptyMap(), ByteArray(0))
                        }
                    }
                    override fun close() = Unit
                }
            }
            assertTrue(reconcileReviewImportsForPairing(stores, store, open))
            assertTrue(abortRemoteUploadForPairing(id, 700L, stores, "upl_run", "home-1", open))
            assertEquals(listOf(
                "GET /app/import/api/$stamp",
                "GET /app/import/api/uploads/upl_run",
                "DELETE /app/import/api/uploads/upl_run",
            ), requests)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun resumablePassReachesLaterAddressBeforeEarlierOpensReturn() {
        val root = Files.createTempDirectory("import-dials")
        val release = CountDownLatch(1)
        val blocked = CountDownLatch(2)
        val closed = CountDownLatch(2)
        val requests = AtomicInteger()
        try {
            val endpoints = (1..3).map { DirectEndpoint("10.0.0.$it", 7657) }
            val stores = testStores(root, endpoints)
            val importRoot = Files.createDirectories(root.resolve("imports"))
            val store = ImportCustodyStore(root = importRoot, dao = MemoryDao(), clock = { 10_000L })
            val id = store.begin("file")!!
            Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), ByteArray(700))
            assertTrue(store.publish(id, "file.bin", "application/octet-stream", 700L))
            runResumableImportUploadLoop(
                stores = stores, importStore = store, control = ResumableImportSessionControl(),
                waitRetry = { error("unexpected retry") },
                openClient = { route, _ ->
                    val last = (route as SyncTransport.Direct).endpoint == endpoints.last()
                    if (!last) {
                        blocked.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    object : CloseablePlHttpClient {
                        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
                            check(last && blocked.count == 0L && path == "/app/network/api/status")
                            requests.incrementAndGet()
                            return HttpResponse(403, emptyMap(), ByteArray(0))
                        }
                        override fun close() { if (!last) closed.countDown() }
                    }
                },
            )
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
            root.toFile().deleteRecursively()
        }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun retryLoopUsesChunkRetryLadderResetsAfterProgressAndResumesWithoutResendingChunks() {
        val root = Files.createTempDirectory("runner-retry-test")
        try {
            val stores = testStores(root)
            val dao = MemoryDao()
            val importRoot = root.resolve("imports").also { Files.createDirectories(it) }
            val store = ImportCustodyStore(root = importRoot, dao = dao, clock = { 10_000L })
            val advertised = 512L * 1024L
            val recovered = 256L * 1024L
            val payload = ByteArray((3 * advertised).toInt()) { ((it * 13) % 251).toByte() }
            val id = store.begin("file")!!
            Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), payload)
            assertTrue(store.publish(id, "archive.bin", "application/octet-stream", payload.size.toLong()))

            val serverData = ByteArrayOutputStream()
            val putOffsets = mutableListOf<Long>()
            var commitSha256: String? = null
            val waits = mutableListOf<Long>()
            val dialCount = AtomicInteger(0)

            val control = ResumableImportSessionControl()
            val outcome = runResumableImportUploadLoop(
                stores = stores,
                importStore = store,
                control = control,
                jitterUnit = { 0.5 },
                waitRetry = {
                    check(dialCount.get() < 10) { "retry loop did not finish" }
                    waits += it
                },
                openClient = { _, _ ->
                    val dial = dialCount.incrementAndGet()
                    // Dials 1 & 2 fail before any progress (1s, then 2s backoff).
                    if (dial <= 2) throw IOException("offline-$dial")
                    // Dial 3 delivers the first piece then drops before the second -> progress resets backoff!
                    // Dial 4 fails right away -> must use fresh 1s backoff (NOT 5s!).
                    if (dial == 4) throw IOException("transient-after-progress")
                    object : PlHttpClient, Closeable {
                        override fun request(
                            method: String,
                            path: String,
                            headers: Map<String, String>,
                            body: ByteArray?,
                            maxResponseBytes: Int,
                        ): HttpResponse = when {
                            method == "GET" && path == "/app/network/api/status" -> HttpResponse(200, emptyMap(), ByteArray(0))
                            method == "GET" && path == "/api/system/status" -> HttpResponse(200, emptyMap(), """{"capabilities":["resumable_import_uploads"]}""".toByteArray())
                            method == "GET" && path == "/app/import/api/sources" -> HttpResponse(200, emptyMap(), """{"sources":[],"resumable":{"threshold_bytes":500,"chunk_bytes":$advertised,"max_file_bytes":${payload.size}}}""".toByteArray())
                            method == "POST" && path == "/app/import/api/uploads" -> HttpResponse(201, emptyMap(), """{"status":"open","client_item_id":"$id","upload_id":"upl_run","next_offset":0,"total_bytes":${payload.size},"chunk_bytes":$advertised}""".toByteArray())
                            method == "GET" && path == "/app/import/api/uploads/upl_run" -> HttpResponse(200, emptyMap(), """{"status":"open","client_item_id":"$id","upload_id":"upl_run","next_offset":${serverData.size()},"total_bytes":${payload.size},"chunk_bytes":$advertised,"phase":"sending"}""".toByteArray())
                            method == "POST" && path == "/app/import/api/uploads/upl_run/commit" -> {
                                commitSha256 = (parseJson(body!!.toString(Charsets.UTF_8)) as Map<*, *>)["sha256"] as String
                                HttpResponse(200, emptyMap(), """{"status":"staged","client_item_id":"$id","recommended_action":"start","path":"/imports/20261125_120001/archive.bin","timestamp":"20261125_120001","replay":false}""".toByteArray())
                            }
                            method == "POST" && path == "/app/import/api/start" -> HttpResponse(200, emptyMap(), """{"status":"ok","task_id":"t1","import_id":"20261125_120001"}""".toByteArray())
                            else -> error("unexpected $method $path")
                        }

                        override fun requestStreaming(
                            method: String,
                            path: String,
                            headers: Map<String, String>,
                            body: StreamingBody,
                            maxResponseBytes: Int,
                        ): HttpResponse {
                            val offset = path.substringAfter("?offset=").toLong()
                            putOffsets += offset
                            if (dial == 3 && offset == advertised) {
                                body.close()
                                throw IOException("dropped mid-transfer")
                            }
                            val buf = ByteArray(1024)
                            body.use {
                                while (true) {
                                    val n = it.readChunk(buf, 0, buf.size)
                                    if (n < 0) break
                                    if (n > 0) serverData.write(buf, 0, n)
                                }
                            }
                            val next = serverData.size().toLong()
                            return HttpResponse(200, emptyMap(), """{"upload_id":"upl_run","next_offset":$next,"total_bytes":${payload.size},"complete":${next >= payload.size}}""".toByteArray())
                        }

                        override fun close() = Unit
                    }
                },
            )

            assertEquals(ResumableImportRunOutcome.FINISHED, outcome)
            assertNull(dao.byId(id))
            assertEquals(bytesToLowerHex(MessageDigest.getInstance("SHA-256").digest(serverData.toByteArray())), commitSha256)
            // Wait ladder: 1s (dial 1), 2s (dial 2), 0ms immediate retry after dial 3 progress, 1s (dial 4)!
            assertEquals(listOf(1_000L, 2_000L, 1_000L), waits)
            assertEquals(listOf(0L, advertised, advertised, advertised + recovered), putOffsets.take(4))
            assertTrue(putOffsets.drop(2).zipWithNext().all { (previous, next) -> next > previous })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun networkChangeInterruptsWedgedClientAndStopReturnsRescheduleAndRespectsAgeGate() {
        val root = Files.createTempDirectory("runner-net-test")
        try {
            val stores = testStores(root)
            val dao = MemoryDao()
            val importRoot = root.resolve("imports").also { Files.createDirectories(it) }
            val store = ImportCustodyStore(root = importRoot, dao = dao, clock = { 10_000L })
            val payload = ByteArray(700) { it.toByte() }
            val id = store.begin("file")!!
            Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), payload)
            assertTrue(store.publish(id, "net.bin", "application/octet-stream", payload.size.toLong()))

            // 1. Closed age gate returns FINISHED immediately without dialing.
            val prevClosed = SyncDrainGate.closed
            var dialedWhenClosed = false
            try {
                SyncDrainGate.closed = { true }
                val res = runResumableImportUploadLoop(
                    stores = stores,
                    importStore = store,
                    control = ResumableImportSessionControl(),
                    openClient = { _, _ -> dialedWhenClosed = true; error("must not dial") },
                )
                assertEquals(ResumableImportRunOutcome.FINISHED, res)
                assertFalse(dialedWhenClosed)
            } finally {
                SyncDrainGate.closed = prevClosed
            }

            // 2. Active socket closed on signalNetworkChange(true), and requestStop yields RESCHEDULE.
            val wedgedEntered = CountDownLatch(1)
            val closedSignal = CountDownLatch(1)
            val stoppedAfterWake = AtomicBoolean(false)
            val control = ResumableImportSessionControl()
            var outcome: ResumableImportRunOutcome? = null

            val worker = thread(name = "test-uidt-runner") {
                outcome = runResumableImportUploadLoop(
                    stores = stores,
                    importStore = store,
                    control = control,
                    openClient = { _, _ ->
                        if (stoppedAfterWake.get()) {
                            control.requestStop()
                            throw IOException("stopped")
                        }
                        object : PlHttpClient, Closeable {
                            override fun request(
                                method: String,
                                path: String,
                                headers: Map<String, String>,
                                body: ByteArray?,
                                maxResponseBytes: Int,
                            ): HttpResponse {
                                wedgedEntered.countDown()
                                assertTrue(closedSignal.await(5, TimeUnit.SECONDS))
                                throw IOException("socket closed on network switch")
                            }

                            override fun close() {
                                stoppedAfterWake.set(true)
                                closedSignal.countDown()
                            }
                        }
                    },
                )
            }
            assertTrue(wedgedEntered.await(5, TimeUnit.SECONDS))
            control.signalNetworkChange(interruptActiveConnection = true)
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertEquals(ResumableImportRunOutcome.RESCHEDULE, outcome)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun keyedResumableRunnerRetriesUnavailableStopsOnRemovedClosedAndAuthStopAndTracksTransfer() {
        val root = Files.createTempDirectory("runner-keyed-test")
        try {
            val refusalStore = app.solstone.platform.identity.file.FilePairingRefusalStore(root.resolve("stores/refusal.json").toFile())
            val stores = testStores(root).copy(pairingRefusalStore = refusalStore)
            stores.publisher.forget()
            val dao = MemoryDao()
            val importRoot = root.resolve("imports").also { Files.createDirectories(it) }
            val store = ImportCustodyStore(root = importRoot, dao = dao, clock = { 10_000L })
            val payload = ByteArray(1024) { it.toByte() }
            val id = store.begin("file")!!
            Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), payload)
            assertTrue(store.publish(id, "doc.pdf", "application/pdf", payload.size.toLong()))

            val pairing = app.solstone.core.identity.PairingGeneration("home-1", "sha256:keyed-1")
            fun keyedAdmission(client: PlHttpClient): KeyedJournal.Admission {
                val browser = object : app.solstone.core.pl.browser.JournalBrowserUpstream {
                    override val isPoisoned = false
                    override fun close() = Unit
                    override fun request(
                        method: String,
                        path: String,
                        headers: Map<String, String>,
                        body: ByteArray?,
                    ): app.solstone.core.pl.browser.BrowserHttpResponse = error("unused")
                }
                return KeyedJournal.State().adopt(pairing, "sha256:ca-1", client, browser, { false }, { false }) as KeyedJournal.Admission
            }

            // 1. Removed returns FINISHED without touching legacy.
            val removedOutcome = runResumableImportUploadLoop(
                stores = stores,
                importStore = store,
                control = ResumableImportSessionControl(),
                openClient = { _, _ -> error("legacy must not be called") },
                acquireKeyed = { KeyedJournal.Removed(pairing) },
            )
            assertEquals(ResumableImportRunOutcome.FINISHED, removedOutcome)

            // 2. HTTP 401 returns FINISHED (AUTH_STOP) without writing pairingRefusalStore.
            val auth401 = keyedAdmission(object : PlHttpClient {
                override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int) =
                    HttpResponse(401, emptyMap(), ByteArray(0))
            })
            assertEquals(
                ResumableImportRunOutcome.FINISHED,
                runResumableImportUploadLoop(
                    stores = stores,
                    importStore = store,
                    control = ResumableImportSessionControl(),
                    openClient = { _, _ -> error("legacy") },
                    acquireKeyed = { auth401 },
                ),
            )
            auth401.close()
            assertFalse(refusalStore.refusedFor(pairing))

            // 2b. HTTP 403 also returns FINISHED without writing pairingRefusalStore.
            val auth403 = keyedAdmission(object : PlHttpClient {
                override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int) =
                    HttpResponse(403, emptyMap(), ByteArray(0))
            })
            assertEquals(
                ResumableImportRunOutcome.FINISHED,
                runResumableImportUploadLoop(
                    stores = stores,
                    importStore = store,
                    control = ResumableImportSessionControl(),
                    openClient = { _, _ -> error("legacy") },
                    acquireKeyed = { auth403 },
                ),
            )
            auth403.close()
            assertFalse(refusalStore.refusedFor(pairing))

            // 2c. Revoking/closing admission mid-upload withholds receipt commit.
            lateinit var midClose: KeyedJournal.Admission
            val midClient = object : PlHttpClient {
                override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse =
                    when (path) {
                        "/app/network/api/status" -> HttpResponse(200, emptyMap(), ByteArray(0))
                        "/api/system/status" -> HttpResponse(200, mapOf("content-type" to "application/json"), """{"capabilities":[]}""".toByteArray())
                        "/app/import/api/sources" -> HttpResponse(200, mapOf("content-type" to "application/json"), """{"sources":[]}""".toByteArray())
                        "/app/import/api/save" -> {
                            midClose.close()
                            HttpResponse(
                                200,
                                mapOf("content-type" to "application/json"),
                                """{"status":"staged","client_item_id":"$id","recommended_action":"start","path":"/imports/20261217_000000/doc.pdf","timestamp":"20261217_000000","replay":false}""".toByteArray(),
                            )
                        }
                        else -> error("unexpected $method $path")
                    }

                override fun requestStreaming(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: StreamingBody,
                    maxResponseBytes: Int,
                ): HttpResponse {
                    body.close()
                    return request(method, path, headers, null, maxResponseBytes)
                }
            }
            midClose = keyedAdmission(midClient)
            assertEquals(
                ResumableImportRunOutcome.RESCHEDULE,
                runResumableImportUploadLoop(
                    stores = stores,
                    importStore = store,
                    control = ResumableImportSessionControl(),
                    onRetryWaiting = { false },
                    openClient = { _, _ -> error("legacy") },
                    acquireKeyed = { midClose },
                ),
            )
            assertNotNull(store.item(id))
            assertNull(dao.rows[id]?.progressPath)
            assertNull(dao.delivery)

            // 3. Unavailable retries via ladder then delivers once admission becomes live.
            val attempts = AtomicInteger(0)
            val sawActiveTransfer = AtomicBoolean(false)
            val okAdmission = keyedAdmission(object : PlHttpClient {
                override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse =
                    when (path) {
                        "/app/network/api/status" -> HttpResponse(200, emptyMap(), ByteArray(0))
                        "/api/system/status" -> HttpResponse(200, mapOf("content-type" to "application/json"), """{"capabilities":[]}""".toByteArray())
                        "/app/import/api/sources" -> HttpResponse(200, mapOf("content-type" to "application/json"), """{"sources":[]}""".toByteArray())
                        "/app/import/api/save" -> HttpResponse(
                            200,
                            mapOf("content-type" to "application/json"),
                            """{"status":"staged","client_item_id":"$id","recommended_action":"start","path":"/imports/20261217_000000/doc.pdf","timestamp":"20261217_000000","replay":false}""".toByteArray(),
                        )
                        "/app/import/api/start" -> HttpResponse(
                            200,
                            mapOf("content-type" to "application/json"),
                            """{"status":"ok","task_id":"t1","import_id":"20261217_000000"}""".toByteArray(),
                        )
                        else -> error("unexpected $method $path")
                    }

                override fun requestStreaming(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: StreamingBody,
                    maxResponseBytes: Int,
                ): HttpResponse {
                    if (SyncTransferActivity.tracker.isActivelyTransferring()) sawActiveTransfer.set(true)
                    val buf = ByteArray(1024)
                    body.use { while (it.readChunk(buf, 0, buf.size) > 0) Unit }
                    return request(method, path, headers, null, maxResponseBytes)
                }
            })
            val waits = mutableListOf<Long>()
            val outcome = runResumableImportUploadLoop(
                stores = stores,
                importStore = store,
                control = ResumableImportSessionControl(),
                jitterUnit = { 0.5 },
                waitRetry = {
                    check(waits.size < 10) { "keyed retry loop did not finish" }
                    waits += it
                },
                openClient = { _, _ -> error("legacy") },
                acquireKeyed = {
                    val n = attempts.incrementAndGet()
                    check(n < 10) { "keyed acquire loop did not finish" }
                    if (n == 1) KeyedJournal.Unavailable else okAdmission
                },
            )
            assertEquals(ResumableImportRunOutcome.FINISHED, outcome)
            assertEquals(1, waits.size)
            assertTrue(sawActiveTransfer.get())

            // 4. SyncDrainGate.closed() stops a live admission immediately without dialing.
            val prevClosed = SyncDrainGate.closed
            SyncDrainGate.closed = { true }
            try {
                assertEquals(
                    ResumableImportRunOutcome.FINISHED,
                    runResumableImportUploadLoop(
                        stores = stores,
                        importStore = store,
                        control = ResumableImportSessionControl(),
                        acquireKeyed = { error("must not acquire when gate closed") },
                    ),
                )
            } finally {
                SyncDrainGate.closed = prevClosed
            }
            okAdmission.close()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    /** A journal that takes any import sent whole, and answers the version question with [version]. */
    private class VersionJournal(private val version: () -> HttpResponse) : CloseablePlHttpClient {
        var itemId = ""
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val json = mapOf("content-type" to "application/json")

        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
            paths += path
            return when (path) {
                "/app/network/api/status" -> HttpResponse(200, emptyMap(), ByteArray(0))
                "/api/system/status" -> version()
                "/app/import/api/sources" -> HttpResponse(200, json, """{"sources":[]}""".toByteArray())
                "/app/import/api/save" -> HttpResponse(200, json,
                    """{"status":"staged","client_item_id":"$itemId","recommended_action":"start","path":"/imports/20261217_000000/doc.pdf","timestamp":"20261217_000000","replay":false}""".toByteArray())
                "/app/import/api/start" -> HttpResponse(200, json, """{"status":"ok","task_id":"t1","import_id":"20261217_000000"}""".toByteArray())
                else -> error("unexpected $method $path")
            }
        }

        override fun requestStreaming(method: String, path: String, headers: Map<String, String>, body: StreamingBody, maxResponseBytes: Int): HttpResponse {
            val buffer = ByteArray(1024)
            body.use { while (it.readChunk(buffer, 0, buffer.size) > 0) Unit }
            return request(method, path, headers, null, maxResponseBytes)
        }

        override fun close() = Unit
    }

    private class VersionRun(val outcome: ResumableImportRunOutcome, val waits: Int, val sent: Boolean, val saved: String?, val asked: Int,
        val refused: Boolean)

    /** One run with nothing saved about the journal's version, on either kind of pairing. */
    private fun runWithUnknownVersion(keyed: Boolean, answers: List<HttpResponse?>): VersionRun {
        val root = Files.createTempDirectory("runner-version")
        try {
            val stores = testStores(root).let { made ->
                val versions = FileJournalVersionStore(root.resolve("versions.tsv").toFile())
                made.copy(journalVersionStore = versions, journalVersionCoordinator = JournalVersionRefreshCoordinator(versions),
                    pairingRefusalStore = app.solstone.platform.identity.file.FilePairingRefusalStore(root.resolve("refusal.json").toFile()))
            }
            val importRoot = Files.createDirectories(root.resolve("imports"))
            val dao = MemoryDao()
            val store = ImportCustodyStore(root = importRoot, dao = dao, clock = { 10_000L })
            val id = store.begin("file")!!
            val staging = importRoot.resolve(".staging").resolve(id)
            Files.write(staging.resolve("payload"), ByteArray(64))
            // Only a journal known to keep captions gets this one.
            Files.write(staging.resolve("caption.txt"), "a caption".toByteArray())
            assertTrue(store.publish(id, "doc.pdf", "application/pdf", 64L))

            var asked = 0
            val journal = VersionJournal { answers.getOrElse(asked++) { answers.last() } ?: throw IOException("no answer") }
            journal.itemId = id
            var waits = 0
            val waitRetry = { _: Long -> check(++waits < 10) { "the run did not end" } }
            val pairing = app.solstone.core.identity.PairingGeneration("home-1", "sha256:cert-1")
            val outcome = if (keyed) {
                stores.publisher.forget()
                val browser = object : app.solstone.core.pl.browser.JournalBrowserUpstream {
                    override val isPoisoned = false
                    override fun close() = Unit
                    override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?):
                        app.solstone.core.pl.browser.BrowserHttpResponse = error("unused")
                }
                val admission = KeyedJournal.State().adopt(pairing, "sha256:ca-1", journal, browser, { false }, { false }) as KeyedJournal.Admission
                admission.use {
                    runResumableImportUploadLoop(stores, store, ResumableImportSessionControl(), waitRetry = waitRetry, acquireKeyed = { admission })
                }
            } else {
                runResumableImportUploadLoop(stores, store, ResumableImportSessionControl(), waitRetry = waitRetry, openClient = { _, _ -> journal })
            }
            return VersionRun(outcome, waits, "/app/import/api/save" in journal.paths, stores.journalVersionStore.load()?.version, asked,
                stores.pairingRefusalStore?.refusedFor(pairing) == true)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun versionAnswer(version: String) =
        HttpResponse(200, emptyMap(), """{"version":{"current":"$version"},"capabilities":[]}""".toByteArray())

    @Test
    fun aRunThatDoesNotKnowTheVersionAsksForItAndSends() {
        for (keyed in listOf(false, true)) {
            val sent = runWithUnknownVersion(keyed, listOf(versionAnswer("2.1.0")))
            assertEquals(ResumableImportRunOutcome.FINISHED, sent.outcome)
            assertTrue(sent.sent, "keyed=$keyed")
            assertEquals("2.1.0", sent.saved)

            val tooOld = runWithUnknownVersion(keyed, listOf(versionAnswer("2.0.10")))
            assertEquals(ResumableImportRunOutcome.FINISHED, tooOld.outcome)
            assertFalse(tooOld.sent, "keyed=$keyed")
            assertEquals("2.0.10", tooOld.saved)
            assertEquals(0, tooOld.waits)
        }
    }

    @Test
    fun aRunKeepsAskingForTheVersionOnlyWhileAnAnswerCouldStillCome() {
        val empty = ByteArray(0)
        for (keyed in listOf(false, true)) {
            for (notYet in listOf(null, HttpResponse(503, emptyMap(), empty), HttpResponse(429, emptyMap(), empty))) {
                val run = runWithUnknownVersion(keyed, listOf(notYet, versionAnswer("2.1.0")))
                assertTrue(run.sent, "keyed=$keyed after ${notYet?.status}")
                assertEquals(1, run.waits, "keyed=$keyed after ${notYet?.status}")
            }
            for (never in listOf(HttpResponse(200, emptyMap(), "{}".toByteArray()), HttpResponse(401, emptyMap(), empty))) {
                val run = runWithUnknownVersion(keyed, listOf(never))
                assertEquals(ResumableImportRunOutcome.FINISHED, run.outcome)
                assertFalse(run.sent, "keyed=$keyed after ${never.status}")
                assertEquals(1, run.asked)
                assertEquals(0, run.waits)
                assertNull(run.saved)
                if (!keyed) assertEquals(never.status == 401, run.refused, "after ${never.status}")
            }
        }
    }
}
