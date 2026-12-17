// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.observer.GlowResult
import app.solstone.core.observer.INGEST_PATH
import app.solstone.core.observer.PROTOCOL_VERSION_HEADER
import app.solstone.core.observer.SEGMENTS_PATH
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.HttpResponse
import app.solstone.core.queue.QueueEvent
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.wireKeys
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.spool.serializeManifest
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.EventRow
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentDaoWithoutIntake
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SyncStateRow
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncWithTransportTest {
    @Test
    fun glowRunsAloneOnlyWithConfirmedAccessAndPropagatesRefusal() {
        for (allowed in listOf(true, false)) for (result in GlowResult.entries) {
            val client = RecordingPlHttpClient(statusOk())
            var invoked = 0
            var refused = 0
            val outcome = syncWithTransport(
                transport = DIRECT,
                openClient = { client },
                store = FakeDrainStore(rows = emptyList()),
                openPayload = { _, _ -> error("no ordinary segments") },
                host = "test-device",
                now = { NOW },
                log = { _, _ -> },
                finisher = dummyFinisher(),
                allowsOwnerMaterial = allowed,
                onRefused = { refused++ },
                glowStage = { connection, current ->
                    assertTrue(current())
                    assertTrue(connection === client)
                    invoked++
                    result
                },
            )
            assertEquals(if (allowed) 1 else 0, invoked)
            assertEquals(if (allowed && result == GlowResult.REFUSED) 1 else 0, refused)
            assertEquals(when {
                !allowed || result == GlowResult.CLEAN -> SyncOutcome.SUCCESS
                result == GlowResult.REFUSED -> SyncOutcome.FAILURE
                else -> SyncOutcome.RETRY
            }, outcome)
        }
    }

    private class Signals {
        var refused = 0
        var authorized = 0
    }

    private fun signalsFor(openClient: () -> RecordingPlHttpClient, allowsOwnerMaterial: Boolean = false): Pair<SyncOutcome, Signals> {
        val signals = Signals()
        val outcome = syncWithTransport(
            transport = DIRECT,
            openClient = { openClient() },
            store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a")))),
            openPayload = { _, _ -> byteArrayOf(1).inputStream() },
            host = "test-device",
            now = { NOW },
            log = { _, _ -> },
            finisher = dummyFinisher(),
            allowsOwnerMaterial = allowsOwnerMaterial,
            onRefused = { signals.refused++ },
            onAuthorized = { signals.authorized++ },
        )
        return outcome to signals
    }

    @Test
    fun stoppedWorkerReleasesFileAndRefusesToOpenTheNextPayload() {
        val root = Files.createTempDirectory("stopped-worker").toFile()
        val row = segment("row")
        val file = BundleFile("audio", "audio.m4a", "sha", 1, "audio/mp4", 0, 1)
        try {
            val dir = root.resolve(row.day).resolve(row.stream).resolve(row.dirSegment)
            dir.mkdirs()
            dir.resolve(file.name).writeBytes(byteArrayOf(1))
            val payloads = WorkerPayloads()
            val stream = payloads.open(root, row, file)
            payloads.close()
            assertFailsWith<java.io.IOException> { stream.read() }
            assertFailsWith<java.io.IOException> { payloads.open(root, row, file) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aStatusProbe401Or403MarksThePairingRefused() {
        listOf(401, 403).forEach { status ->
            val (outcome, signals) = signalsFor({ RecordingPlHttpClient(HttpResponse(status, emptyMap(), ByteArray(0))) })
            assertEquals(SyncOutcome.RETRY, outcome)
            assertEquals(1, signals.refused)
            assertEquals(0, signals.authorized)
        }
    }

    @Test
    fun anAcceptedStatusProbeMarksThePairingAuthorized() {
        val (_, signals) = signalsFor({ RecordingPlHttpClient(statusOk()) })
        assertEquals(1, signals.authorized)
        assertEquals(0, signals.refused)
    }

    // Inverted from the old rule, under which any TLS exception marked the pairing refused. Only a
    // stop marks it now, and a TLS failure that is not the journal's verdict (here, a peer that
    // never proved itself) is unreachable: retried, never refused. Falsified by the old classifier.
    @Test
    fun aTlsFailureThatIsNotAVerdictRetriesAndAnUnreachableJournalSaysNothing() {
        val (tls, tlsSignals) = signalsFor({ throw javax.net.ssl.SSLPeerUnverifiedException("bad cert") })
        assertEquals(SyncOutcome.RETRY, tls)
        assertEquals(0, tlsSignals.refused)

        val (offline, offlineSignals) = signalsFor({ throw java.net.ConnectException("connection refused") })
        assertEquals(SyncOutcome.RETRY, offline)
        assertEquals(0, offlineSignals.refused)
        assertEquals(0, offlineSignals.authorized)

        val (busy, busySignals) = signalsFor({ RecordingPlHttpClient(HttpResponse(503, emptyMap(), ByteArray(0))) })
        assertEquals(SyncOutcome.RETRY, busy)
        assertEquals(0, busySignals.refused)
        assertEquals(0, busySignals.authorized)
    }

    // The journal's refusal on the status probe decides the attempt but marks nothing below a stop:
    // the TLS path marks the device refused only when the credential stops, which the attempt's
    // guard records. Falsified by marking on any refusal (46 would read as refused).
    @Test
    fun aRefusalBelowTheStopRetriesWithoutMarkingThePairingRefused() {
        for ((failure, code) in listOf(
            app.solstone.core.pl.HandshakeFailure.TLS_CERTIFICATE_UNKNOWN to 46,
            app.solstone.core.pl.HandshakeFailure.TLS_REFUSED to 80,
        )) {
            val attempt = app.solstone.core.pl.JournalAttempt.untracked(app.solstone.core.identity.PairingGeneration("home", "sha256:client"))
            val signals = Signals()
            val outcome = syncWithTransport(
                transport = DIRECT,
                openClient = {
                    object : app.solstone.core.pl.PlHttpClient, java.io.Closeable {
                        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse =
                            throw app.solstone.core.pl.JournalRefusalException(failure, code)
                        override fun close() = Unit
                    }
                },
                store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a")))),
                openPayload = { _, _ -> byteArrayOf(1).inputStream() },
                host = "test-device",
                now = { NOW },
                log = { _, _ -> },
                finisher = dummyFinisher(),
                allowsOwnerMaterial = true,
                onRefused = { signals.refused++ },
                onAuthorized = { signals.authorized++ },
                attempt = attempt,
            )
            assertEquals(SyncOutcome.RETRY, outcome, "$failure")
            assertTrue(attempt.decided)
            assertEquals(0, signals.refused, "$failure")
        }
    }

    @Test
    fun aSendRefusedForAuthMarksThePairingRefused() {
        val (outcome, signals) = signalsFor(
            {
                RecordingPlHttpClient(
                    statusOk(),
                    uploadRequiredSegments(),
                    HttpResponse(403, emptyMap(), "not authorized".toByteArray()),
                )
            },
            allowsOwnerMaterial = true,
        )
        assertEquals(SyncOutcome.FAILURE, outcome)
        assertEquals(1, signals.refused)
    }

    @Test
    fun pairedTransportDrainsWithoutLegacyRegistrationHealthOrObserverHandleHeader() {
        transports.forEach { transport ->
            val trace = runTrace(
                transport = transport,
                responses = listOf(statusOk(), uploadRequiredSegments(), ingestAccepted()),
            )

            assertEquals(SyncOutcome.SUCCESS, trace.outcome)
            assertEquals(listOf(transport), trace.openedTransports)
            assertEquals(
                listOf(
                    "GET /app/network/api/status",
                    "GET $SEGMENTS_PATH/$WORK_TEST_DAY?source=audio",
                    "POST $INGEST_PATH",
                ),
                trace.client.requests.map { "${it.method} ${it.path}" },
            )
            assertV3(trace.client.requests[1])
            assertV3(trace.client.requests[2])
            assertNoLegacyHeaders(trace.client.requests)
            assertEquals(QueueState.EVICTED, trace.store.row(trace.segmentId).state)
            assertFalse(Files.exists(trace.segmentDir))
            assertEquals(null, trace.store.row(trace.segmentId).lastError)
            assertTrue(trace.client.closed)
        }
    }

    @Test
    fun reconcileUnavailableLeavesSegmentUnclaimedForDirectAndRelay() {
        transports.forEach { transport ->
            val trace = runTrace(
                transport = transport,
                responses = listOf(statusOk(), HttpResponse(503, emptyMap(), "unavailable".toByteArray())),
            )

            assertEquals(SyncOutcome.RETRY, trace.outcome)
            assertEquals(QueueState.SEALED, trace.store.row(trace.segmentId).state)
            assertEquals(0, trace.store.row(trace.segmentId).attemptCount)
            assertEquals(null, trace.store.row(trace.segmentId).lastAttemptAt)
            assertTrue(trace.store.events.isEmpty())
            assertEquals(
                listOf("GET /app/network/api/status", "GET $SEGMENTS_PATH/$WORK_TEST_DAY?source=audio"),
                trace.client.requests.map { "${it.method} ${it.path}" },
            )
            assertNoLegacyHeaders(trace.client.requests)
        }
    }

    @Test
    fun retryClassIngestRejectionsReturnRetryFor5xx408425And429ForDirectAndRelay() {
        listOf(503, 408, 425, 429).forEach { status ->
            transports.forEach { transport ->
                val trace = runTrace(
                    transport = transport,
                    responses = listOf(
                        statusOk(),
                        uploadRequiredSegments(),
                        HttpResponse(status, emptyMap(), "retry later".toByteArray()),
                    ),
                )

                assertEquals(SyncOutcome.RETRY, trace.outcome)
                assertEquals(QueueState.FAILED, trace.store.row(trace.segmentId).state)
                assertEquals(1, trace.store.row(trace.segmentId).attemptCount)
                assertEquals(status, trace.store.row(trace.segmentId).lastStatusCode)
                assertEquals("retry", trace.store.row(trace.segmentId).lastError)
                assertEquals(
                    listOf(
                        "GET /app/network/api/status",
                        "GET $SEGMENTS_PATH/$WORK_TEST_DAY?source=audio",
                        "POST $INGEST_PATH",
                    ),
                    trace.client.requests.map { "${it.method} ${it.path}" },
                )
                assertNoLegacyHeaders(trace.client.requests)
            }
        }
    }

    @Test
    fun authIngestRejectionsHaltFor401And403ForDirectAndRelay() {
        listOf(401, 403).forEach { status ->
            transports.forEach { transport ->
                val trace = runTrace(
                    transport = transport,
                    responses = listOf(
                        statusOk(),
                        uploadRequiredSegments(),
                        HttpResponse(status, emptyMap(), "not authorized".toByteArray()),
                    ),
                )

                assertEquals(SyncOutcome.FAILURE, trace.outcome)
                assertEquals(QueueState.FAILED, trace.store.row(trace.segmentId).state)
                assertEquals(1, trace.store.row(trace.segmentId).attemptCount)
                assertEquals(status, trace.store.row(trace.segmentId).lastStatusCode)
                assertEquals("auth halted", trace.store.row(trace.segmentId).lastError)
                assertNoLegacyHeaders(trace.client.requests)
            }
        }
    }

    @Test
    fun anOpenerTlsFailureIsUnreachableAndRetriesLikeAvailability() {
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))

        val trustOutcome = syncWithTransport(
            transport = DIRECT,
            openClient = { throw javax.net.ssl.SSLPeerUnverifiedException("bad cert") },
            store = store,
            openPayload = { _, _ -> byteArrayOf(1).inputStream() },
            host = "test-device",
            now = { NOW },
            log = { _, _ -> },
            finisher = dummyFinisher(),
            allowsOwnerMaterial = true,
        )
        // Inverted: the opener's TLS failure happens before this client confirmed the journal, so
        // it is not a verdict. Falsified by the old classifier, which failed the run as refused.
        assertEquals(SyncOutcome.RETRY, trustOutcome)

        val availOutcome = syncWithTransport(
            transport = DIRECT,
            openClient = { throw java.net.ConnectException("connection refused") },
            store = store,
            openPayload = { _, _ -> byteArrayOf(1).inputStream() },
            host = "test-device",
            now = { NOW },
            log = { _, _ -> },
            finisher = dummyFinisher(),
            allowsOwnerMaterial = true,
        )
        assertEquals(SyncOutcome.RETRY, availOutcome)
    }

    @Test
    fun allowsOwnerMaterialFalseReturnsSuccessWithoutReconcileOrIngest() {
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))
        val client = RecordingPlHttpClient(statusOk())

        val outcome = syncWithTransport(
            transport = DIRECT,
            openClient = { client },
            store = store,
            openPayload = { _, _ -> byteArrayOf(1).inputStream() },
            host = "test-device",
            now = { NOW },
            log = { _, _ -> },
            finisher = dummyFinisher(),
            allowsOwnerMaterial = false,
        )
        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertEquals(listOf("GET /app/network/api/status"), client.requests.map { "${it.method} ${it.path}" })
        assertEquals(QueueState.SEALED, store.row("a").state)
    }

    @Test
    fun aFailedCapabilityReadSkipsCalendarAndDoesNotOverwrite() {
        val calendar = segment("cal").copy(stream = CALENDAR_STREAM)
        val store = FakeDrainStore(calendar, files = mapOf("cal" to listOf(file("cal"))))
        val updates = mutableListOf<Boolean>()
        val client = RecordingPlHttpClient(statusOk(), HttpResponse(503, emptyMap(), ByteArray(0)))

        val outcome = syncWithTransport(
            transport = DIRECT,
            openClient = { client },
            store = store,
            openPayload = { _, _ -> byteArrayOf(1).inputStream() },
            host = "test-device",
            now = { NOW },
            log = { _, _ -> },
            finisher = dummyFinisher(),
            allowsOwnerMaterial = true,
            onCalendarCapability = { updates += it },
        )

        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertTrue(updates.isEmpty())
        assertEquals(QueueState.SEALED, store.row("cal").state)
        assertEquals(
            listOf("GET /app/network/api/status", "GET /api/system/status"),
            client.requests.map { "${it.method} ${it.path}" },
        )
    }

    @Test
    fun aJournalWithoutCalendarNotesSkipsThoseFilesAndStillDrainsObserverFiles() {
        val mainId = "$WORK_TEST_DAY/$MAIN_STREAM/a"
        val calendarId = "$WORK_TEST_DAY/$CALENDAR_STREAM/cal"
        val main = segment(mainId).copy(segment = "a", dirSegment = "a")
        val calendar = segment(calendarId).copy(stream = CALENDAR_STREAM, segment = "cal", dirSegment = "cal", sealedAt = 2)
        val store = FakeDrainStore(
            main,
            calendar,
            files = mapOf(
                mainId to listOf(file(mainId).copy(name = "a.bin", sha256 = "sha-a")),
                calendarId to listOf(file(calendarId).copy(sourceId = CALENDAR_STREAM, name = "note.ndjson")),
            ),
        )
        val updates = mutableListOf<Boolean>()
        val client = RecordingPlHttpClient(
            statusOk(),
            HttpResponse(200, emptyMap(), """{"capabilities":["segments"]}""".toByteArray()),
            uploadRequiredSegments(),
            ingestAccepted(),
        )

        val outcome = syncWithTransport(
            transport = DIRECT,
            openClient = { client },
            store = store,
            openPayload = { _, _ -> byteArrayOf(1).inputStream() },
            host = "test-device",
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
            allowsOwnerMaterial = true,
            onCalendarCapability = { updates += it },
        )

        assertEquals(SyncOutcome.SUCCESS, outcome, store.logs.joinToString())
        assertEquals(listOf(false), updates)
        assertEquals(QueueState.SEALED, store.row(calendarId).state)
        assertEquals(QueueState.UPLOADED, store.row(mainId).state)
        assertTrue(client.requests.any { it.method == "POST" && it.path == INGEST_PATH })
        assertTrue(client.requests.none { it.body?.decodeToString()?.contains("note.ndjson") == true })
    }

    @Test
    fun aCalendarSealedDuringAnOrdinaryDrainWaitsForItsOwnCapabilityCheck() {
        val mainId = "$WORK_TEST_DAY/$MAIN_STREAM/a"
        val calendarId = "$WORK_TEST_DAY/$CALENDAR_STREAM/cal"
        val store = FakeDrainStore(segment(mainId).copy(segment = "a", dirSegment = "a"),
            files = mapOf(mainId to listOf(file(mainId).copy(name = "a.bin", sha256 = "sha-a"))))
        val client = RecordingPlHttpClient(statusOk(), uploadRequiredSegments(), ingestAccepted())
        val outcome = syncWithTransport(
            transport = DIRECT,
            openClient = { client },
            store = store,
            openPayload = { _, _ ->
                store.add(segment(calendarId).copy(stream = CALENDAR_STREAM, segment = "cal", dirSegment = "cal"),
                    listOf(file(calendarId).copy(sourceId = CALENDAR_STREAM, name = "note.ndjson")))
                byteArrayOf(1).inputStream()
            },
            host = "test-device",
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
            allowsOwnerMaterial = true,
        )
        assertEquals(SyncOutcome.SUCCESS, outcome, store.logs.joinToString())
        assertEquals(QueueState.UPLOADED, store.row(mainId).state)
        assertEquals(QueueState.SEALED, store.row(calendarId).state)
        assertTrue(client.requests.none { it.body?.decodeToString()?.contains("note.ndjson") == true })
        assertTrue(client.requests.none { it.path == "/api/system/status" })
    }

    @Test
    fun syncWithTransportReadsPhysicalSpoolManifestAndUploadsStoredZone() {
        val zone = if (ZoneId.systemDefault().id == "America/Denver") ZoneId.of("Asia/Tokyo") else ZoneId.of("America/Denver")
        val startMs = LocalDateTime.of(2026, 1, 15, 12, 0).atZone(zone).toInstant().toEpochMilli()
        val keys = wireKeys(startMs, startMs + 300_000, zone)
        val dirSegment = "${keys.segment}__ws${keys.startEpochMs}"
        check(dirSegment != keys.segment)

        val root = Files.createTempDirectory("sync-backlog-zone")
        val spool = root.resolve("spool")
        val segmentId = "${keys.day}/$MAIN_STREAM/$dirSegment"
        val segmentDir = spool.resolve(keys.day).resolve(MAIN_STREAM).resolve(dirSegment)
        Files.createDirectories(segmentDir)
        Files.write(segmentDir.resolve("a.bin"), byteArrayOf(1))

        val sealed = SealedSegment(
            stream = MAIN_STREAM,
            key = SegmentKey(keys.day, keys.segment),
            wireKeys = keys,
            payloads = emptyList(),
            gaps = emptyList(),
        )
        val bundleManifest = BundleManifest(
            key = SegmentKey(keys.day, keys.segment),
            files = listOf(
                BundleFile(
                    sourceId = "audio",
                    name = "a.bin",
                    sha256 = "sha-a",
                    byteSize = 1,
                    mediaType = "application/octet-stream",
                    captureStartEpochMs = keys.startEpochMs,
                    captureEndEpochMs = keys.endEpochMs,
                ),
            ),
            gaps = emptyList(),
        )
        val manifestText = serializeManifest(sealed, bundleManifest)
        Files.write(segmentDir.resolve("manifest"), manifestText.toByteArray())

        val segmentRow = segment(segmentId).copy(day = keys.day, stream = MAIN_STREAM, segment = keys.segment, dirSegment = dirSegment)
        val fileRow = file(segmentId).copy(name = "a.bin", sha256 = "sha-a")
        val store = FakeDrainStore(
            segmentRow,
            files = mapOf(segmentId to listOf(fileRow)),
        )
        val dao = object : SegmentDaoWithoutIntake() {
            override fun insertReceipt(receipt: app.solstone.platform.persistence.room.WatchBundleReceiptRow) = Unit
            override fun receiptByBundleId(bundleId: String): app.solstone.platform.persistence.room.WatchBundleReceiptRow? = null
            override fun insertSegment(segment: SegmentRow) = Unit
            override fun insertFiles(files: List<SegmentFileRow>) = Unit
            override fun insertEvents(events: List<EventRow>) = Unit
            override fun segmentsByState(state: QueueState): List<SegmentRow> = emptyList()
            override fun segmentsForDrain(stream: String): List<SegmentRow> = store.segmentsForDrain()
            override fun segmentsByDay(day: String): List<SegmentRow> = emptyList()
            override fun segmentById(id: String): SegmentRow? = store.rowOrNull(id)
            override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
            override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = store.filesBySegmentId(segmentId)
            override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = store.recordAttempt(id, attempts, at, homeInstanceId)
            override fun recordUploaded(id: String): Int = store.recordUploaded(id)
            override fun recordFailure(id: String, code: Int?, error: String?): Int = store.recordFailure(id, code, error)
            override fun upsertSyncState(row: SyncStateRow) = store.upsertSyncState(row)
            override fun syncState(): SyncStateRow? = store.syncState()
            override fun pendingCount(stream: String, homeInstanceId: String?): Int = store.pendingCount(stream, homeInstanceId)
            override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
            override fun segmentState(id: String): QueueState? = store.rowOrNull(id)?.state
            override fun updateState(id: String, state: QueueState): Int {
                val event = when (state) {
                    QueueState.EVICTED -> QueueEvent.FINISH
                    QueueState.UPLOADING -> QueueEvent.START_UPLOAD
                    QueueState.UPLOADED -> QueueEvent.MARK_UPLOADED
                    QueueState.FAILED -> QueueEvent.MARK_FAILED
                    QueueState.SEALED -> QueueEvent.SEAL
                    QueueState.RECORDING -> error("illegal")
                }
                store.advanceState(id, event)
                return 1
            }
            override fun deleteFilesBySegmentId(segmentId: String): Int = 0
            override fun deleteFilesBySegmentIds(segmentIds: List<String>): Int = 0
        }
        val finisher = ConfirmedCopyFinisher(spoolRoot = spool, dao = dao)
        val client = RecordingPlHttpClient(statusOk(), uploadRequiredSegments(), ingestAccepted())

        val outcome = syncWithTransport(
            transport = DIRECT,
            openClient = { client },
            store = store,
            openPayload = { segment, file -> openPayloadFor(spool.toFile(), segment, file) },
            spoolDir = spool.toFile(),
            host = "test-device",
            now = { NOW },
            log = { _, _ -> },
            finisher = finisher,
            allowsOwnerMaterial = true,
        )

        assertEquals(SyncOutcome.SUCCESS, outcome)
        val postRequest = client.requests.first { it.method == "POST" && it.path == INGEST_PATH }
        assertV3(postRequest)
        val postBody = requireNotNull(postRequest.body).toString(Charsets.UTF_8)
        assertEquals(zone.id, keys.zoneId)
        assertTrue(postBody.contains("\"tz\":\"${keys.zoneId}\""))
        assertTrue(postBody.contains("\"utc_offset_seconds\":${keys.utcOffsetSeconds}"))
        assertTrue(postBody.contains("\"host\":\"test-device\""))
        assertTrue(postBody.contains("\"platform\":\"android\""))
        assertTrue(postBody.contains("\"day\":\"${keys.day}\""))
        assertTrue(postBody.contains("\"segment\":\"${keys.segment}\""))
        if (ZoneId.systemDefault().id != keys.zoneId) {
            assertFalse(postBody.contains("\"tz\":\"${ZoneId.systemDefault().id}\""))
        }
    }

    private fun runTrace(
        transport: SyncTransport,
        responses: List<HttpResponse>,
    ): Trace {
        val root = Files.createTempDirectory("sync-trace")
        val spool = root.resolve("spool")
        val segmentId = "$WORK_TEST_DAY/$MAIN_STREAM/a"
        val segmentDir = spool.resolve(segmentId)
        Files.createDirectories(segmentDir)
        Files.write(segmentDir.resolve("a.bin"), byteArrayOf(1))
        val manifestText = """
            solstone-bundle-manifest-v1
            day=$WORK_TEST_DAY
            segment=a
            startEpochMs=1
            endEpochMs=2
            zoneId=UTC
            utcOffsetSeconds=0
            [files]
            audio	a.bin	sha-a	1	application/octet-stream	1	2
            [gaps]
        """.trimIndent()
        Files.write(segmentDir.resolve("manifest"), manifestText.toByteArray())

        val segmentRow = segment(segmentId).copy(day = WORK_TEST_DAY, stream = MAIN_STREAM, segment = "a", dirSegment = "a")
        val fileRow = file(segmentId).copy(name = "a.bin", sha256 = "sha-a")
        val store = FakeDrainStore(
            segmentRow,
            files = mapOf(segmentId to listOf(fileRow)),
        )
        val dao = object : SegmentDaoWithoutIntake() {
            override fun insertReceipt(receipt: app.solstone.platform.persistence.room.WatchBundleReceiptRow) = Unit
            override fun receiptByBundleId(bundleId: String): app.solstone.platform.persistence.room.WatchBundleReceiptRow? = null
            override fun insertSegment(segment: SegmentRow) = Unit
            override fun insertFiles(files: List<SegmentFileRow>) = Unit
            override fun insertEvents(events: List<EventRow>) = Unit
            override fun segmentsByState(state: QueueState): List<SegmentRow> = emptyList()
            override fun segmentsForDrain(stream: String): List<SegmentRow> = store.segmentsForDrain()
            override fun segmentsByDay(day: String): List<SegmentRow> = emptyList()
            override fun segmentById(id: String): SegmentRow? = store.rowOrNull(id)
            override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
            override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = store.filesBySegmentId(segmentId)
            override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = store.recordAttempt(id, attempts, at, homeInstanceId)
            override fun recordUploaded(id: String): Int = store.recordUploaded(id)
            override fun recordFailure(id: String, code: Int?, error: String?): Int = store.recordFailure(id, code, error)
            override fun upsertSyncState(row: SyncStateRow) = store.upsertSyncState(row)
            override fun syncState(): SyncStateRow? = store.syncState()
            override fun pendingCount(stream: String, homeInstanceId: String?): Int = store.pendingCount(stream, homeInstanceId)
            override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
            override fun segmentState(id: String): QueueState? = store.rowOrNull(id)?.state
            override fun updateState(id: String, state: QueueState): Int {
                val event = when (state) {
                    QueueState.EVICTED -> QueueEvent.FINISH
                    QueueState.UPLOADING -> QueueEvent.START_UPLOAD
                    QueueState.UPLOADED -> QueueEvent.MARK_UPLOADED
                    QueueState.FAILED -> QueueEvent.MARK_FAILED
                    QueueState.SEALED -> QueueEvent.SEAL
                    QueueState.RECORDING -> error("illegal")
                }
                store.advanceState(id, event)
                return 1
            }
            override fun deleteFilesBySegmentId(segmentId: String): Int = 0
            override fun deleteFilesBySegmentIds(segmentIds: List<String>): Int = 0
        }
        val finisher = ConfirmedCopyFinisher(spoolRoot = spool, dao = dao)
        val client = RecordingPlHttpClient(*responses.toTypedArray())
        val openedTransports = mutableListOf<SyncTransport>()

        val outcome = syncWithTransport(
            transport = transport,
            openClient = {
                openedTransports += it
                client
            },
            store = store,
            openPayload = { _: SegmentRow, _: BundleFile -> byteArrayOf(1).inputStream() },
            host = "test-device",
            now = { NOW },
            log = { _, _ -> },
            finisher = finisher,
            allowsOwnerMaterial = true,
        )
        return Trace(outcome, store, client, openedTransports, segmentId, segmentDir)
    }

    private fun assertV3(request: RecordedRequest) {
        assertEquals("3", request.headers[PROTOCOL_VERSION_HEADER])
    }

    private fun assertNoLegacyHeaders(requests: List<RecordedRequest>) {
        assertFalse(requests.any { "X-Solstone-Observer" in it.headers })
        assertFalse(requests.any { "Authorization" in it.headers })
    }

    private data class Trace(
        val outcome: SyncOutcome,
        val store: FakeDrainStore,
        val client: RecordingPlHttpClient,
        val openedTransports: List<SyncTransport>,
        val segmentId: String,
        val segmentDir: Path,
    )

    private companion object {
        const val NOW = 1_000_000L
        val DIRECT = SyncTransport.Direct(DirectEndpoint("192.0.2.10", 7657))
        val RELAY = SyncTransport.Relay("https://link.solstone.app", "home", "device-token")
        val transports = listOf(DIRECT, RELAY)

        fun statusOk(): HttpResponse = HttpResponse(200, emptyMap(), ByteArray(0))

        fun uploadRequiredSegments(): HttpResponse = HttpResponse(
            200,
            emptyMap(),
            """{"items":[{"key":"remote","observed":true,"files":[]}],"total":1,"protocol_version":3}""".toByteArray(),
        )

        fun ingestAccepted(): HttpResponse =
            HttpResponse(
                200,
                emptyMap(),
                """{"status":"ok","segment":"srv-a","file_descriptors":[{"submitted":"a.bin","written":"a.bin","size":1,"sha256":"sha-a","disposition":"written"}]}""".toByteArray(),
            )
    }
}
